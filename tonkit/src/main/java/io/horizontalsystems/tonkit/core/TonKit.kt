package io.horizontalsystems.tonkit.core

import android.content.Context
import com.tonapps.blockchain.ton.contract.BaseWalletContract
import com.tonapps.blockchain.ton.contract.WalletV4R2Contract
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.api.TonApi
import io.horizontalsystems.tonkit.api.TonApiListener
import io.horizontalsystems.tonkit.models.Event
import io.horizontalsystems.tonkit.models.EventInfo
import io.horizontalsystems.tonkit.models.Jetton
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.models.TagQuery
import io.horizontalsystems.tonkit.models.TagToken
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.tonkit.signer.SecretKeySigner
import io.horizontalsystems.tonkit.signer.SignatureVerifier
import io.horizontalsystems.tonkit.storage.KitDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.logging.HttpLoggingInterceptor.Level
import org.ton.api.pub.PublicKeyEd25519
import java.math.BigInteger

class TonKit(
    private val address: Address,
    private val apiListener: TonApiListener,
    private val accountManager: AccountManager,
    private val jettonManager: JettonManager,
    private val eventManager: EventManager,
    private val transactionSender: TransactionSender,
    val network: Network,
    private val transactionSigner: TransactionSigner,
    private val tonWallet: TonWallet,
) {
    val receiveAddress get() = address

    val syncStateFlow by accountManager::syncStateFlow
    val accountFlow by accountManager::accountFlow
    val jettonSyncStateFlow by jettonManager::syncStateFlow
    val jettonBalanceMapFlow by jettonManager::jettonBalanceMapFlow
    val eventSyncStateFlow by eventManager::syncStateFlow

    val account get() = accountFlow.value
    val jettonBalanceMap get() = jettonBalanceMapFlow.value

    private val coroutineScope = CoroutineScope(Dispatchers.Default)

    init {
        coroutineScope.launch {
            apiListener.transactionFlow.collect {
                handleEvent(it)
            }
        }
    }

    suspend fun refresh() {
        sync()
    }

    suspend fun start() = coroutineScope {
        listOf(
            async {
                sync()
            },
            async {
                startListener()
            }
        ).awaitAll()
    }

    fun stop() {
        this.stopListener()
    }

    private suspend fun handleEvent(eventId: String) {
        repeat(3) {
            delay(5000)
            if (eventManager.isEventCompleted(eventId)) {
                return
            }

            sync()
        }
    }

    fun events(tagQuery: TagQuery, beforeLt: Long? = null, limit: Int? = null): List<Event> {
        return eventManager.events(tagQuery, beforeLt, limit)
    }

    fun eventFlow(tagQuery: TagQuery): Flow<EventInfo> {
        return eventManager.eventFlow(tagQuery)
    }

    fun tagTokens(): List<TagToken> {
        return eventManager.tagTokens()
    }

    suspend fun estimateFee(boc: String): BigInteger {
        requireKey()

        return transactionSender.estimateFee(boc)
    }

    suspend fun estimateFee(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
    ): BigInteger {
        return transactionSender.estimateFee(recipient, amount, comment)
    }

    suspend fun estimateFee(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
    ): BigInteger {
        return transactionSender.estimateFee(jettonWallet, recipient, amount, comment)
    }

    /**
     * Sends TON signed by [signer], which must be the signer of this wallet. The kit builds the
     * message; the signer receives the 32-byte hash of the wallet's signing message, and its
     * 64-byte signature is verified against its public key before anything is sent. Failures
     * throw [SignError]; an exception of the signer is rethrown unchanged.
     */
    suspend fun send(
        recipient: FriendlyAddress,
        amount: SendAmount,
        comment: String?,
        signer: ISigner,
    ) {
        transactionSender.send(recipient, amount, comment, signer)
    }

    /** Sends a jetton signed by [signer], as the TON send does. */
    suspend fun send(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
        signer: ISigner,
    ) {
        transactionSender.send(jettonWallet, recipient, amount, comment, signer)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use send(recipient, amount, comment, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun send(recipient: FriendlyAddress, amount: SendAmount, comment: String?) {
        transactionSender.send(recipient, amount, comment)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use send(jettonWallet, recipient, amount, comment, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun send(
        jettonWallet: Address,
        recipient: FriendlyAddress,
        amount: BigInteger,
        comment: String?,
    ) {
        transactionSender.send(jettonWallet, recipient, amount, comment)
    }

    suspend fun send(boc: String) {
        requireKey()

        transactionSender.send(boc)
    }

    // A wallet known by its address alone neither sends nor estimates a ready-made message, as
    // before; one that has a public key does, its messages being signed outside the kit.
    private fun requireKey() {
        if (tonWallet.publicKey == null) throw WalletError.WatchOnly
    }

    private fun requireNetwork(request: SendRequestEntity) = TransactionSigner.requireNetwork(request, network)

    fun startListener() {
        apiListener.start(address = address)
    }

    fun stopListener() {
        apiListener.stop()
    }

    suspend fun sync() = coroutineScope {
        listOf(
            async {
                accountManager.sync()
            },
            async {
                jettonManager.sync()
            },
            async {
                eventManager.sync()
            },
        ).awaitAll()
    }

    /**
     * Builds the external message of a TonConnect request and has [signer] sign it, as the
     * sends do. The signer must be the signer of this wallet.
     */
    suspend fun sign(request: SendRequestEntity, signer: ISigner): String {
        requireNetwork(request)

        return transactionSigner.sign(request, signer, address)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use sign(request, signer) with an ISigner, so that the private key stays outside the kit")
    suspend fun sign(request: SendRequestEntity): String {
        val tonWallet = tonWallet as? TonWallet.FullAccess ?: throw WalletError.WatchOnly
        requireNetwork(request)

        return transactionSigner.sign(request, tonWallet)
    }

    suspend fun getDetails(request: SendRequestEntity): Event {
        return transactionSigner.getDetails(request, tonWallet)
    }

//    enum WalletVersion {
//        case v3
//        case v4
//        case v5
//    }

    sealed class SyncError : Error() {
        data object NotStarted : SyncError() {
            override val message = "Not Started"
        }
    }

    sealed class WalletError : Error() {
        /** The wallet has no key for this: no public key to build with, or no private key to sign with. */
        data object WatchOnly : WalletError()
    }

    // An Exception, unlike the errors above: a refused signer or signature is something a caller
    // recovers from, and its `catch (e: Exception)` must see it as it sees the signer's own errors
    sealed class SignError : Exception() {
        /** The signer's public key is not a 32-byte ed25519 key. */
        data object InvalidPublicKey : SignError()

        /** The signer returned something other than 64 bytes. */
        data object InvalidSignatureLength : SignError()

        /** The signature is not valid for the signer's public key and the bytes it was asked to sign. */
        data object InvalidSignature : SignError()

        /** The signer's public key is not the key of this wallet, or the request names another wallet as its sender. */
        data object SignerMismatch : SignError()

        /** The request names another network than this wallet's. */
        data object NetworkMismatch : SignError()
    }

//    enum SendAmount {
//        case amount(value: BigUInt)
//        case max
//    }

    companion object {
        private val okHttpClient: OkHttpClient by lazy {
            val logging = HttpLoggingInterceptor()
            logging.level = Level.NONE
            OkHttpClient.Builder()
                .addInterceptor(logging)
                .build()
        }

        private val authorizedClients = mutableMapOf<String, OkHttpClient>()

        // Requests without a key fall under the tonapi.io anonymous tier, which is
        // rate limited per IP and fails for users behind shared IPs (VPN, CGNAT).
        @Synchronized
        private fun okHttpClient(apiKey: String?): OkHttpClient {
            if (apiKey.isNullOrBlank()) return okHttpClient

            return authorizedClients.getOrPut(apiKey) {
                okHttpClient.newBuilder()
                    .addInterceptor { chain ->
                        val request = chain.request().newBuilder()
                            .header("Authorization", "Bearer $apiKey")
                            .build()
                        chain.proceed(request)
                    }
                    .build()
            }
        }

        fun getInstance(
            tonWallet: TonWallet,
            network: Network,
            context: Context,
            walletId: String,
            apiKey: String? = null,
        ): TonKit {
            val address = tonWallet.address

            val database = KitDatabase.getInstance(context, "${walletId}-${network.name}")

            val client = okHttpClient(apiKey)
            val api = TonApi(network, client)
            val transactionSigner = getTransactionSigner(api)

            val accountManager = AccountManager(address, api, database.accountDao())
            val jettonManager = JettonManager(address, api, database.jettonDao())
            val eventManager = EventManager(address, api, database.eventDao())

            val transactionSender = TransactionSender(
                api = api,
                sender = address,
                publicKey = tonWallet.publicKey,
                signer = (tonWallet as? TonWallet.FullAccess)?.let { SecretKeySigner(it.privateKey) },
            )

            val apiListener = TonApiListener(network, client)

            return TonKit(
                address,
                apiListener,
                accountManager,
                jettonManager,
                eventManager,
                transactionSender,
                network,
                transactionSigner,
                tonWallet
            )
        }

        fun getTonApi(network: Network, apiKey: String? = null) =
            TonApi(network, okHttpClient(apiKey))
        fun getTransactionSigner(api: TonApi) = TransactionSigner(api)

        suspend fun getJetton(network: Network, address: Address, apiKey: String? = null): Jetton {
            return getTonApi(network, apiKey).getJettonInfo(address)
        }

        /** The V4R2 wallet contract of an ed25519 public key (32 bytes). */
        fun contract(publicKey: ByteArray): BaseWalletContract {
            SignatureVerifier.validate(publicKey)
            return WalletV4R2Contract(publicKey = PublicKeyEd25519(publicKey.copyOf()))
        }

        /** The address of the V4R2 wallet of an ed25519 public key (32 bytes). */
        fun address(publicKey: ByteArray): Address {
            return Address(contract(publicKey).address)
        }

        fun validateAddress(address: String) {
            Address.parse(address)
        }
    }

    sealed class SendAmount {
        data class Amount(val value: BigInteger) : SendAmount()
        data object Max : SendAmount()
    }

}