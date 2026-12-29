package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.contract.WalletVersion
import com.tonapps.blockchain.ton.extensions.EmptyPrivateKeyEd25519
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.icu.Coins
import com.tonapps.tonkeeper.core.entities.TransferEntity
import com.tonapps.wallet.api.entity.BalanceEntity
import com.tonapps.wallet.data.account.Wallet
import com.tonapps.wallet.data.account.entities.WalletEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.api.IApi
import io.horizontalsystems.tonkit.api.TonApi
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.tonkit.signer.SecretKeySigner
import io.tonapi.models.EmulateMessageToWalletRequestParamsInner
import org.ton.api.pk.PrivateKeyEd25519
import org.ton.api.pub.PublicKeyEd25519
import java.math.BigInteger

/**
 * @param publicKey the key of the sender's wallet contract, which fee estimates are built with;
 * null when only the address is known
 * @param signer signs the transfers of the deprecated calls that bring no signer; null for a
 * wallet whose private key is not held
 */
class TransactionSender internal constructor(
    private val api: IApi,
    private val sender: Address,
    private val publicKey: PublicKeyEd25519?,
    private val signer: ISigner?,
) {
    @Deprecated("Use the sends that take an ISigner, so that the private key stays outside the kit")
    constructor(api: TonApi, sender: Address, privateKey: PrivateKeyEd25519) :
            this(api, sender, privateKey.publicKey(), SecretKeySigner(privateKey))

    private suspend fun safeTimeout(ttl: Long = 5 * 60) = try {
        val rawTime = api.getRawTime()
        rawTime + ttl
    } catch(e: Throwable) {
        System.currentTimeMillis() / 1000 + ttl
    }

    suspend fun estimateFee(boc: String): BigInteger {
        val params = listOf(EmulateMessageToWalletRequestParamsInner(sender.toRaw(), 1_000_000_000))

        return api.estimateFee(boc, params)
    }

    suspend fun estimateFee(recipient: FriendlyAddress, amount: TonKit.SendAmount, comment: String?): BigInteger {
        val transfer = getTonTransferEntity(recipient, amount, comment, contractKey())
        val message = transfer.toSignedMessage(EmptyPrivateKeyEd25519)
        val params = listOf(EmulateMessageToWalletRequestParamsInner(sender.toRaw(), 1_000_000_000))

        return api.estimateFee(message.base64(), params)
    }

    suspend fun estimateFee(jettonWallet: Address, recipient: FriendlyAddress, amount: BigInteger, comment: String?): BigInteger {
        val transfer = getJettonTransferEntity(jettonWallet, recipient, amount, comment, contractKey())
        val message = transfer.toSignedMessage(EmptyPrivateKeyEd25519)
        val params = listOf(EmulateMessageToWalletRequestParamsInner(sender.toRaw(), 1_000_000_000))

        return api.estimateFee(message.base64(), params)
    }

    /**
     * Sends TON signed by [signer], which must be the signer of the sender's V4R2 wallet. The
     * signer receives the 32-byte hash of the wallet's signing message; nothing is sent unless
     * its 64-byte signature is valid for its public key.
     */
    suspend fun send(recipient: FriendlyAddress, amount: TonKit.SendAmount, comment: String?, signer: ISigner) {
        val publicKey = contractKey(signer)
        val transfer = getTonTransferEntity(recipient, amount, comment, publicKey)

        api.send(boc(transfer, signer, publicKey))
    }

    /** Sends a jetton signed by [signer], as the TON send does. */
    suspend fun send(jettonWallet: Address, recipient: FriendlyAddress, amount: BigInteger, comment: String?, signer: ISigner) {
        val publicKey = contractKey(signer)
        val transfer = getJettonTransferEntity(jettonWallet, recipient, amount, comment, publicKey)

        api.send(boc(transfer, signer, publicKey))
    }

    @Deprecated("Use send(recipient, amount, comment, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun send(recipient: FriendlyAddress, amount: TonKit.SendAmount, comment: String?) {
        send(recipient, amount, comment, signer ?: throw TonKit.WalletError.WatchOnly)
    }

    @Deprecated("Use send(jettonWallet, recipient, amount, comment, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun send(jettonWallet: Address, recipient: FriendlyAddress, amount: BigInteger, comment: String?) {
        send(jettonWallet, recipient, amount, comment, signer ?: throw TonKit.WalletError.WatchOnly)
    }

    suspend fun send(boc: String) {
        api.send(boc)

    }

    private suspend fun boc(transfer: TransferEntity, signer: ISigner, publicKey: PublicKeyEd25519): String {
        val message = ExternalMessageTransferBuilder.externalMessage(
            contract = transfer.contract,
            seqno = transfer.seqno,
            transfer = transfer.unsignedBody,
            signer = signer,
            publicKey = publicKey.key.toByteArray()
        )

        return message.base64()
    }

    private fun contractKey(): PublicKeyEd25519 {
        return publicKey ?: throw TonKit.WalletError.WatchOnly
    }

    // The message is built for the wallet of the signer's key. A signer of another wallet is
    // refused before any request: its message would spend from that wallet, not from the sender.
    private fun contractKey(signer: ISigner): PublicKeyEd25519 {
        val publicKey = signer.publicKey.copyOf()
        if (TonKit.address(publicKey) != sender) throw TonKit.SignError.SignerMismatch

        return PublicKeyEd25519(publicKey)
    }

    private suspend fun getTonTransferEntity(
        recipient: FriendlyAddress,
        amount: TonKit.SendAmount,
        comment: String?,
        publicKey: PublicKeyEd25519,
    ): TransferEntity {
        val value: BigInteger
        val isMax: Boolean

        when (amount) {
            is TonKit.SendAmount.Amount -> {
                value = amount.value
                isMax = false
            }
            TonKit.SendAmount.Max -> {
                value = BigInteger.ZERO
                isMax = true
            }
        }

        return getTransferEntity(value, isMax, recipient, comment, sender.toRaw(), true, publicKey)
    }

    private suspend fun getJettonTransferEntity(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        publicKey: PublicKeyEd25519,
    ): TransferEntity {
        return getTransferEntity(amount, false, recipient, comment, jettonWallet.toRaw(), false, publicKey)
    }

    private suspend fun getTransferEntity(
        value: BigInteger,
        isMax: Boolean,
        recipient: FriendlyAddress,
        comment: String?,
        walletAddress: String,
        isTon: Boolean,
        publicKey: PublicKeyEd25519,
    ): TransferEntity {
        val seqno = api.getAccountSeqno(sender)
        val timeout = safeTimeout()

        val walletEntity = WalletEntity(
            id = "id",
            publicKey = publicKey,
            type = Wallet.Type.Default,
            version = WalletVersion.V4R2,
            label = Wallet.Label("", "", 0),
            ledger = null
        )

        // Using Coins.DEFAULT_DECIMALS for jetton instead of its own decimals is ok.
        // At the end amount will be converted to long using the same Coins.DEFAULT_DECIMALS
        val transfer = TransferEntity.Builder(walletEntity)
            .setSeqno(seqno)
            .setAmount(Coins.of(value.toBigDecimal(Coins.DEFAULT_DECIMALS)))
            .setMax(isMax)
            .setDestination(recipient.addrStd)
            .setBounceable(recipient.isBounceable)
            .setComment(comment)
            .setValidUntil(timeout)
            .setToken(BalanceEntity(isTon, walletAddress))
            .build()
        return transfer
    }
}
