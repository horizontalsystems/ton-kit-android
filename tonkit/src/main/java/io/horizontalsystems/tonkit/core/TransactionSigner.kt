package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.contract.WalletVersion
import com.tonapps.blockchain.ton.extensions.EmptyPrivateKeyEd25519
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.wallet.data.account.Wallet
import com.tonapps.wallet.data.account.entities.MessageBodyEntity
import com.tonapps.wallet.data.account.entities.WalletEntity
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.api.IApi
import com.tonapps.blockchain.ton.TonNetwork
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.tonkit.signer.SecretKeySigner
import io.horizontalsystems.tonkit.signer.SignatureVerifier
import org.ton.api.pub.PublicKeyEd25519
import org.ton.contract.wallet.WalletTransfer
import kotlin.math.min

class TransactionSigner(private val api: IApi) {

    /** What the request would do, emulated for [tonWallet]: its public key is enough. */
    suspend fun getDetails(request: SendRequestEntity, tonWallet: TonWallet): Event {
        val publicKey = tonWallet.publicKey ?: throw TonKit.WalletError.WatchOnly

        return emulate(request, walletEntity(publicKey))
    }

    /** What the request would do, emulated for the V4R2 wallet of a 32-byte ed25519 public key. */
    suspend fun getDetails(request: SendRequestEntity, publicKey: ByteArray): Event {
        SignatureVerifier.validate(publicKey)

        return emulate(request, walletEntity(PublicKeyEd25519(publicKey.copyOf())))
    }

    /**
     * Builds the external message of the request for the V4R2 wallet of the signer's public key
     * and has [signer] sign it. The signer receives the 32-byte hash of the wallet's signing
     * message; its 64-byte signature is verified against its public key before the message is
     * returned.
     */
    suspend fun sign(request: SendRequestEntity, signer: ISigner): String {
        return sign(request, signer, null)
    }

    // The signer's key is read once: the key checked against [address] is the key the wallet is
    // built for and the signature is verified with. A null [address] accepts any signer.
    internal suspend fun sign(request: SendRequestEntity, signer: ISigner, address: Address?): String {
        val publicKey = signer.publicKey.copyOf()
        SignatureVerifier.validate(publicKey)
        if (address != null && TonKit.address(publicKey) != address) throw TonKit.SignError.SignerMismatch

        val walletEntity = walletEntity(PublicKeyEd25519(publicKey))
        requireSender(request, walletEntity)

        val seqno = api.getAccountSeqno(walletEntity.accountId)
        val data = messageBody(
            walletEntity,
            seqno,
            getSafeValidUntil(request.validUntil),
            request.transfers
        )
        val message = ExternalMessageTransferBuilder.externalMessage(
            contract = walletEntity.contract,
            seqno = data.seqno,
            transfer = data.body,
            signer = signer,
            publicKey = publicKey
        )
        return message.base64()
    }

    @Deprecated("Use sign(request, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun sign(request: SendRequestEntity, tonWallet: TonWallet.FullAccess): String {
        return sign(request, SecretKeySigner(tonWallet.privateKey))
    }

    private fun walletEntity(publicKey: PublicKeyEd25519) = WalletEntity(
        id = "id",
        publicKey = publicKey,
        type = Wallet.Type.Default,
        version = WalletVersion.V4R2,
        label = Wallet.Label("", "", 0)
    )

    companion object {
        // A request that names its network is signed only for that network; one that names none
        // is taken to be for the network of the wallet
        internal fun requireNetwork(request: SendRequestEntity, network: Network) {
            if (!request.data.has("network")) return

            val requested = when (request.network) {
                TonNetwork.MAINNET -> Network.MainNet
                TonNetwork.TESTNET -> Network.TestNet
            }
            if (requested != network) throw TonKit.SignError.NetworkMismatch
        }
    }

    // A request that names its sender is previewed and signed only for that wallet, so that a
    // preview is never shown for a request the signing then refuses
    private fun requireSender(request: SendRequestEntity, wallet: WalletEntity) {
        val from = request.fromAccountId
        if (from != null && !from.equals(wallet.accountId, ignoreCase = true)) throw TonKit.SignError.SignerMismatch
    }

    private suspend fun emulate(request: SendRequestEntity, wallet: WalletEntity): Event {
        requireSender(request, wallet)

        val seqno = api.getAccountSeqno(wallet.accountId)
        val data = messageBody(
            wallet,
            seqno,
            getSafeValidUntil(request.validUntil),
            request.transfers
        )
        val cell = wallet.sign(EmptyPrivateKeyEd25519, data.seqno, data.body)

        val emulated = api.emulate(cell.base64(), wallet.testnet)
        return Event.fromApi(emulated.event)
    }

    private fun messageBody(
        wallet: WalletEntity,
        seqno: Int,
        validUntil: Long,
        transfers: List<WalletTransfer>,
    ): MessageBodyEntity {
        val body = wallet.createBody(seqno, validUntil, transfers)
        return MessageBodyEntity(seqno, body, validUntil)
    }

    private suspend fun TransactionSigner.getSafeValidUntil(validUntil: Long): Long {
        if (validUntil == 0L) {
            return safeTimeout()
        }
        return min(safeTimeout(), validUntil)
    }

    private suspend fun safeTimeout(ttl: Long = 5 * 60) = try {
        val rawTime = api.getRawTime()
        rawTime + ttl
    } catch(e: Throwable) {
        System.currentTimeMillis() / 1000 + ttl
    }

}
