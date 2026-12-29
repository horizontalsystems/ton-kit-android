package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.contract.WalletVersion
import com.tonapps.blockchain.ton.extensions.EmptyPrivateKeyEd25519
import com.tonapps.blockchain.ton.extensions.base64
import com.tonapps.blockchain.ton.extensions.loadRemainingBits
import com.tonapps.blockchain.ton.extensions.parseCell
import com.tonapps.icu.Coins
import com.tonapps.tonkeeper.core.entities.TransferEntity
import com.tonapps.wallet.api.entity.BalanceEntity
import com.tonapps.wallet.data.account.Wallet
import com.tonapps.wallet.data.account.WalletProof
import com.tonapps.wallet.data.account.entities.ProofDomainEntity
import com.tonapps.wallet.data.account.entities.WalletEntity
import com.tonapps.wallet.data.core.entity.SendRequestEntity
import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.FriendlyAddress
import io.horizontalsystems.tonkit.models.Network
import io.horizontalsystems.tonkit.signer.SecretKeySigner
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.tonkit.signer.SignatureVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.ton.api.pk.PrivateKeyEd25519
import org.ton.cell.Cell
import org.ton.cell.CellBuilder
import org.ton.crypto.base64
import java.math.BigInteger

class SignerTest {
    private val seed = ByteArray(32) { (it + 1).toByte() }
    private val privateKey = PrivateKeyEd25519(seed)
    private val publicKey = privateKey.publicKey().key.toByteArray()
    private val otherPrivateKey = PrivateKeyEd25519(ByteArray(32) { (it + 2).toByte() })

    private val address = TonKit.address(publicKey)
    private val recipient = FriendlyAddress.parse("0:" + "ab".repeat(32))
    private val jettonWallet = Address.parse("0:" + "cd".repeat(32))
    private val amount = TonKit.SendAmount.Amount(BigInteger("1500000000"))
    private val validUntil = FakeApi.NETWORK_TIME + 5 * 60L

    private fun sender(api: FakeApi, heldKey: PrivateKeyEd25519? = null) = TransactionSender(
        api = api,
        sender = address,
        publicKey = privateKey.publicKey(),
        signer = heldKey?.let { SecretKeySigner(it) },
    )

    private fun signer() = MockSigner(publicKey, privateKey)

    private val walletEntity = WalletEntity(
        id = "id",
        publicKey = privateKey.publicKey(),
        type = Wallet.Type.Default,
        version = WalletVersion.V4R2,
        label = Wallet.Label("", "", 0),
        ledger = null
    )

    private fun transferEntity(
        seqno: Int = FakeApi.SEQNO,
        max: Boolean = false,
        comment: String? = "hello",
        jetton: Boolean = false,
    ) = TransferEntity.Builder(walletEntity)
        .setSeqno(seqno)
        .setAmount(Coins.of((if (max) BigInteger.ZERO else amount.value).toBigDecimal(Coins.DEFAULT_DECIMALS)))
        .setMax(max)
        .setDestination(recipient.addrStd)
        .setBounceable(recipient.isBounceable)
        .setComment(comment)
        .setValidUntil(validUntil)
        .setToken(BalanceEntity(!jetton, if (jetton) jettonWallet.toRaw() else address.toRaw()))
        .build()

    /** The message as the kit built it before signers existed: the library signs with the key. */
    private fun referenceBoc(transfer: TransferEntity) = transfer.toSignedMessage(privateKey).base64()

    /** The signature and the signing message of a sent message of a deployed wallet. */
    private fun signatureAndSigningMessage(boc: String): Pair<ByteArray, Cell> {
        val body = boc.parseCell().refs.last()
        val slice = body.beginParse()
        val signature = slice.loadBits(512).toByteArray()
        val remainingBits = slice.loadRemainingBits()
        val signingMessage = CellBuilder.createCell {
            storeBits(remainingBits)
            storeRefs(body.refs)
        }

        return Pair(signature, signingMessage)
    }

    private fun request(messages: Int = 2, from: String? = null, network: String? = null) = SendRequestEntity(
        data = JSONObject(
            """{${from?.let { "\"from\":\"$it\"," } ?: ""}${network?.let { "\"network\":\"$it\"," } ?: ""}"valid_until":${FakeApi.NETWORK_TIME + 100},"messages":[""" +
                    (1..messages).joinToString(",") {
                        """{"address":"${recipient.addrStd.toString(userFriendly = true)}","amount":"${1000 * it}"}"""
                    } + "]}"
        ),
        tonConnectRequestId = "1",
        dAppId = "dApp",
    )

    private fun referenceBoc(request: SendRequestEntity, seqno: Int = FakeApi.SEQNO): String {
        val body = walletEntity.createBody(seqno, FakeApi.NETWORK_TIME + 100L, request.transfers)
        return walletEntity.sign(privateKey, seqno, body).base64()
    }

    private fun assertSignError(expected: TonKit.SignError, signer: MockSigner, api: FakeApi = FakeApi()) = runBlocking {
        val failures = listOf(
            runCatching { sender(api).send(recipient, amount, "hello", signer) },
            runCatching { sender(api).send(jettonWallet, recipient, BigInteger.ONE, "hello", signer) },
            runCatching { TransactionSigner(api).sign(request(), signer) },
        )

        failures.forEach { assertSame(expected, it.exceptionOrNull()) }
        assertTrue(api.sent.isEmpty())
    }

    // The three steps against the library

    @Test
    fun aMessageAssembledAroundAnOutsideSignature_isTheOneTheLibrarySignsWithTheKey() {
        val transfers = listOf(
            transferEntity(),
            transferEntity(comment = null),
            transferEntity(max = true, comment = null),
            transferEntity(jetton = true),
            // An undeployed wallet: the message carries the state init
            transferEntity(seqno = 0),
            transferEntity(seqno = 0, jetton = true),
        )

        for (transfer in transfers) {
            val hash = ExternalMessageTransferBuilder.signingHash(transfer.unsignedBody)
            // Made outside: by the key alone, over the 32 bytes
            val signature = privateKey.sign(hash)

            val assembled = ExternalMessageTransferBuilder.externalMessage(
                contract = transfer.contract,
                seqno = transfer.seqno,
                transfer = transfer.unsignedBody,
                signature = signature
            )

            assertEquals(32, hash.size)
            assertEquals(64, signature.size)
            assertEquals(referenceBoc(transfer), assembled.base64())
        }
    }

    @Test
    fun aTonConnectMessageAssembledAroundAnOutsideSignature_isTheOneTheLibrarySignsWithTheKey() {
        for (seqno in listOf(0, FakeApi.SEQNO)) {
            val request = request()
            val transfer = ExternalMessageTransferBuilder.transfer(walletEntity.contract, seqno, FakeApi.NETWORK_TIME + 100L, request.transfers)
            val signature = privateKey.sign(ExternalMessageTransferBuilder.signingHash(transfer))

            val assembled = ExternalMessageTransferBuilder.externalMessage(walletEntity.contract, seqno, transfer, signature)

            assertEquals(referenceBoc(request, seqno), assembled.base64())
        }
    }

    @Test
    fun theKeySignsTheSameBytesEveryTime() {
        val hash = ExternalMessageTransferBuilder.signingHash(transferEntity().unsignedBody)

        assertArrayEquals(privateKey.sign(hash), privateKey.sign(hash))
    }

    // Sends

    @Test
    fun signerAndPrivateKeyPathsBuildTheSameTonTransfer() = runBlocking {
        val viaSigner = FakeApi()
        val viaPrivateKey = FakeApi()

        sender(viaSigner).send(recipient, amount, "hello", signer())
        sender(viaSigner).send(recipient, TonKit.SendAmount.Max, null, signer())
        @Suppress("DEPRECATION")
        sender(viaPrivateKey, privateKey).send(recipient, amount, "hello")
        @Suppress("DEPRECATION")
        sender(viaPrivateKey, privateKey).send(recipient, TonKit.SendAmount.Max, null)

        val reference = listOf(referenceBoc(transferEntity()), referenceBoc(transferEntity(max = true, comment = null)))
        assertEquals(reference, viaSigner.sent)
        assertEquals(reference, viaPrivateKey.sent)
        // The messages the kit sent before it had signers
        assertEquals(listOf(SIGNED, SIGNED_MAX), viaSigner.sent)
    }

    @Test
    fun signerAndPrivateKeyPathsBuildTheSameTonTransferOfAnUndeployedWallet() = runBlocking {
        val viaSigner = FakeApi(seqno = 0)
        val viaPrivateKey = FakeApi(seqno = 0)

        sender(viaSigner).send(recipient, amount, "hello", signer())
        @Suppress("DEPRECATION")
        sender(viaPrivateKey, privateKey).send(recipient, amount, "hello")

        assertEquals(listOf(referenceBoc(transferEntity(seqno = 0))), viaSigner.sent)
        assertEquals(viaSigner.sent, viaPrivateKey.sent)
    }

    // A jetton transfer carries a random query id, so two sends never give the same bytes:
    // each message is checked against the key instead.
    @Test
    fun signerAndPrivateKeyPathsSignAJettonTransferAlike() = runBlocking {
        val api = FakeApi()
        val signer = signer()

        sender(api).send(jettonWallet, recipient, BigInteger.ONE, "hello", signer)
        @Suppress("DEPRECATION")
        sender(api, privateKey).send(jettonWallet, recipient, BigInteger.ONE, "hello")

        assertEquals(2, api.sent.size)
        for (boc in api.sent) {
            val (signature, signingMessage) = signatureAndSigningMessage(boc)

            assertArrayEquals(privateKey.sign(signingMessage.hash()), signature)
            // The whole message is the one the library makes with the key for this signing message
            assertEquals(walletEntity.sign(privateKey, FakeApi.SEQNO, signingMessage).base64(), boc)
        }
        assertArrayEquals(signatureAndSigningMessage(api.sent.first()).second.hash(), signer.messages.single())
    }

    @Test
    fun signerAndPrivateKeyPathsBuildTheSameTonConnectMessage() = runBlocking {
        val api = FakeApi()
        val request = request()

        val viaSigner = TransactionSigner(api).sign(request, signer())
        @Suppress("DEPRECATION")
        val viaPrivateKey = TransactionSigner(api).sign(request, TonWallet.Seed(seed))

        assertEquals(referenceBoc(request), viaSigner)
        assertEquals(viaSigner, viaPrivateKey)
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun signerReceivesTheSigningMessageHashOnce() = runBlocking {
        val signer = signer()

        sender(FakeApi()).send(recipient, amount, "hello", signer)

        val hash = ExternalMessageTransferBuilder.signingHash(transferEntity().unsignedBody)
        assertEquals(1, signer.messages.size)
        assertArrayEquals(hash, signer.messages.single())
        assertEquals(32, signer.messages.single().size)
    }

    @Test
    fun tonConnectSignerReceivesTheSigningMessageHashOnce() = runBlocking {
        val signer = signer()
        val request = request()

        TransactionSigner(FakeApi()).sign(request, signer)

        val transfer = ExternalMessageTransferBuilder.transfer(walletEntity.contract, FakeApi.SEQNO, FakeApi.NETWORK_TIME + 100L, request.transfers)
        assertEquals(1, signer.messages.size)
        assertArrayEquals(ExternalMessageTransferBuilder.signingHash(transfer), signer.messages.single())
    }

    // An untrusted signer

    @Test
    fun signatureOfAnotherKeyIsRefused() {
        assertSignError(TonKit.SignError.InvalidSignature, MockSigner(publicKey, otherPrivateKey))
    }

    @Test
    fun signatureOverOtherBytesIsRefused() {
        val signer = MockSigner(publicKey, privateKey, transform = { message ->
            message.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        })

        assertSignError(TonKit.SignError.InvalidSignature, signer)
    }

    @Test
    fun signatureOfWrongLengthIsRefused() {
        assertSignError(TonKit.SignError.InvalidSignatureLength, MockSigner(publicKey) { ByteArray(63) })
        assertSignError(TonKit.SignError.InvalidSignatureLength, MockSigner(publicKey) { ByteArray(65) })
        assertSignError(TonKit.SignError.InvalidSignatureLength, MockSigner(publicKey) { ByteArray(0) })
    }

    @Test
    fun dummySignatureIsRefused() {
        assertSignError(TonKit.SignError.InvalidSignature, MockSigner(publicKey) { ByteArray(64) })
        // What fee estimation signs with
        assertSignError(TonKit.SignError.InvalidSignature, MockSigner(publicKey) { EmptyPrivateKeyEd25519.sign(it) })
    }

    @Test
    fun tamperedSignatureIsRefused() {
        for (index in listOf(0, 31, 32, 63)) {
            val signer = MockSigner(publicKey) { message ->
                privateKey.sign(message).also { it[index] = (it[index].toInt() xor 1).toByte() }
            }

            assertSignError(TonKit.SignError.InvalidSignature, signer)
        }
    }

    // The same signature with the group order added to S: valid in arithmetic, not canonical
    @Test
    fun malleatedSignatureIsRefused() {
        val order = BigInteger("7237005577332262213973186563042994240857116359379907606001950938285454250989")
        val signer = MockSigner(publicKey) { message ->
            val signature = privateKey.sign(message)
            val s = BigInteger(1, signature.copyOfRange(32, 64).reversedArray()) + order
            val bytes = s.toByteArray().reversedArray().copyOf(32)

            signature.copyOf(32) + bytes
        }

        assertSignError(TonKit.SignError.InvalidSignature, signer)
    }

    @Test
    fun publicKeyOfWrongLengthIsRefusedBeforeAnyRequest() {
        for (key in listOf(publicKey + 0, publicKey.copyOf(31), ByteArray(0))) {
            val api = FakeApi()
            val signer = MockSigner(key, privateKey)

            assertSignError(TonKit.SignError.InvalidPublicKey, signer, api)

            assertTrue(api.calls.isEmpty())
            assertTrue(signer.messages.isEmpty())
        }
    }

    @Test
    fun signerOfAnotherWalletIsRefusedBeforeAnyRequest() = runBlocking {
        val api = FakeApi()
        val signer = MockSigner(otherPrivateKey.publicKey().key.toByteArray(), otherPrivateKey)

        val failures = listOf(
            runCatching { sender(api).send(recipient, amount, "hello", signer) },
            runCatching { sender(api).send(jettonWallet, recipient, BigInteger.ONE, "hello", signer) },
        )

        failures.forEach { assertSame(TonKit.SignError.SignerMismatch, it.exceptionOrNull()) }
        assertTrue(api.calls.isEmpty())
        assertTrue(signer.messages.isEmpty())
    }

    @Test
    fun signerThatChangesItsKeyIsRefused() = runBlocking {
        // Shows the key of the wallet to the first read and its own key afterwards
        class ChangingSigner : ISigner {
            var reads = 0
            var signed = 0
            override val publicKey: ByteArray
                get() = if (reads++ == 0) this@SignerTest.publicKey else otherPrivateKey.publicKey().key.toByteArray()

            override suspend fun sign(message: ByteArray): ByteArray {
                signed++
                return otherPrivateKey.sign(message)
            }
        }

        val api = FakeApi()
        val sending = ChangingSigner()
        val signing = ChangingSigner()

        val failures = listOf(
            runCatching { sender(api).send(recipient, amount, "hello", sending) },
            runCatching { TransactionSigner(api).sign(request(), signing, address) },
        )

        failures.forEach { assertSame(TonKit.SignError.InvalidSignature, it.exceptionOrNull()) }
        assertEquals(1, sending.reads)
        assertEquals(1, signing.reads)
        assertTrue(api.calls.none { it.startsWith("send") })
    }

    @Test
    fun signerOfAnotherWalletIsRefusedForTheWalletOfTheKit() = runBlocking {
        val api = FakeApi()
        val signer = MockSigner(otherPrivateKey.publicKey().key.toByteArray(), otherPrivateKey)

        val error = runCatching { TransactionSigner(api).sign(request(), signer, address) }.exceptionOrNull()

        assertSame(TonKit.SignError.SignerMismatch, error)
        assertTrue(api.calls.isEmpty())
        assertTrue(signer.messages.isEmpty())
    }

    @Test
    fun requestOfAnotherWalletIsNotSigned() = runBlocking {
        val api = FakeApi()
        val signer = signer()
        val other = TonKit.address(otherPrivateKey.publicKey().key.toByteArray())

        val error = runCatching { TransactionSigner(api).sign(request(from = other.toRaw()), signer) }.exceptionOrNull()

        assertSame(TonKit.SignError.SignerMismatch, error)
        assertTrue(api.calls.isEmpty())
        assertTrue(signer.messages.isEmpty())

        // The request of the signer's own wallet is signed as one that names no sender
        assertEquals(
            TransactionSigner(FakeApi()).sign(request(), signer()),
            TransactionSigner(FakeApi()).sign(request(from = address.toRaw()), signer()),
        )
    }

    @Test
    fun aCallCancelledWhileTheSignerWorks_isToldSoWhateverTheSignerReturned() = runBlocking {
        val api = FakeApi()
        // Answers with something that is no signature, after its caller was cancelled
        val signer = MockSigner(publicKey) {
            currentCoroutineContext().cancel()
            ByteArray(63)
        }
        val errors = mutableListOf<Throwable?>()

        launch { errors += runCatching { sender(api).send(recipient, amount, "hello", signer) }.exceptionOrNull() }.join()
        launch { errors += runCatching { TransactionSigner(api).sign(request(), signer) }.exceptionOrNull() }.join()

        assertEquals(2, errors.size)
        errors.forEach { assertTrue("$it", it is CancellationException) }
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun requestOfAnotherWalletIsNotPreviewed() = runBlocking {
        val api = FakeApi()
        val other = TonKit.address(otherPrivateKey.publicKey().key.toByteArray())
        val request = request(from = other.toRaw())

        val errors = listOf(
            runCatching { TransactionSigner(api).getDetails(request, publicKey) }.exceptionOrNull(),
            runCatching { TransactionSigner(api).getDetails(request, TonWallet.PublicKey(publicKey)) }.exceptionOrNull(),
        )

        errors.forEach { assertSame(TonKit.SignError.SignerMismatch, it) }
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun requestOfAnotherNetworkIsRefused() {
        fun error(network: String?, kit: Network) =
            runCatching { TransactionSigner.requireNetwork(request(network = network), kit) }.exceptionOrNull()

        assertSame(TonKit.SignError.NetworkMismatch, error("-3", Network.MainNet))
        assertSame(TonKit.SignError.NetworkMismatch, error("-239", Network.TestNet))
        assertEquals(null, error("-239", Network.MainNet))
        assertEquals(null, error("-3", Network.TestNet))
        // A request that names no network is for the network of the wallet
        assertEquals(null, error(null, Network.MainNet))
        assertEquals(null, error(null, Network.TestNet))
    }

    @Test
    fun signErrorsAreCaughtAsExceptions() {
        val caught = try {
            throw TonKit.SignError.InvalidSignature
        } catch (e: Exception) {
            e
        }

        assertSame(TonKit.SignError.InvalidSignature, caught)
    }

    @Test
    fun signerErrorIsRethrownUnchanged() = runBlocking {
        val failure = MockSigner.Failure()
        val api = FakeApi()
        val signer = MockSigner(publicKey) { throw failure }

        val failures = listOf(
            runCatching { sender(api).send(recipient, amount, "hello", signer) },
            runCatching { sender(api).send(jettonWallet, recipient, BigInteger.ONE, "hello", signer) },
            runCatching { TransactionSigner(api).sign(request(), signer) },
        )

        failures.forEach { assertSame(failure, it.exceptionOrNull()) }
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun cancellationIsRethrownUnchanged() = runBlocking {
        val cancellation = CancellationException("Cancelled by the user")
        val api = FakeApi()
        val signer = MockSigner(publicKey) { throw cancellation }

        val failures = listOf(
            runCatching { sender(api).send(recipient, amount, "hello", signer) },
            runCatching { TransactionSigner(api).sign(request(), signer) },
        )

        failures.forEach { assertSame(cancellation, it.exceptionOrNull()) }
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun aCallCancelledWhileTheSignerWorks_sendsNothing() = runBlocking {
        val api = FakeApi()
        // Answers with a valid signature, but only after its caller was cancelled
        val signer = MockSigner(publicKey) { message ->
            currentCoroutineContext().cancel()
            privateKey.sign(message)
        }
        var boc: String? = null

        launch { sender(api).send(recipient, amount, "hello", signer) }.join()
        launch { boc = TransactionSigner(api).sign(request(), signer) }.join()

        assertEquals(2, signer.messages.size)
        assertTrue(api.sent.isEmpty())
        assertEquals(null, boc)
    }

    @Test
    fun aSignerThatChangesTheBytesItWasGiven_changesNothing() = runBlocking {
        val api = FakeApi()
        val signer = MockSigner(publicKey) { message ->
            privateKey.sign(message).also { message.fill(0) }
        }

        sender(api).send(recipient, amount, "hello", signer)

        assertEquals(listOf(SIGNED), api.sent)
    }

    // No signer

    @Test
    fun emulationNeedsNoSigner() = runBlocking {
        val api = FakeApi()

        assertEquals(BigInteger.TEN, sender(api).estimateFee(recipient, amount, "hello"))
        assertEquals(BigInteger.TEN, sender(api).estimateFee(jettonWallet, recipient, BigInteger.ONE, null))

        assertEquals(transferEntity().toSignedMessage(EmptyPrivateKeyEd25519).base64(), api.estimated.first())
        assertEquals(UNSIGNED, api.estimated.first())
        assertEquals(2, api.estimated.size)
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun tonConnectEmulationNeedsNoSigner() = runBlocking {
        val request = request()
        val body = walletEntity.createBody(FakeApi.SEQNO, FakeApi.NETWORK_TIME + 100L, request.transfers)
        val expected = walletEntity.sign(EmptyPrivateKeyEd25519, FakeApi.SEQNO, body).base64()

        val byWallet = FakeApi()
        val byPublicKey = FakeApi()
        // The fake does not emulate
        val failures = listOf(
            runCatching { TransactionSigner(byWallet).getDetails(request, TonWallet.PublicKey(publicKey)) },
            runCatching { TransactionSigner(byPublicKey).getDetails(request, publicKey) },
        )

        failures.forEach { assertTrue(it.exceptionOrNull() is FakeApi.Unused) }
        assertEquals(listOf(expected), byWallet.emulated)
        assertEquals(listOf(expected), byPublicKey.emulated)
    }

    @Test
    fun aWalletKnownByItsAddress_cannotBeEmulatedForATonConnectRequest() = runBlocking {
        val failure = runCatching {
            TransactionSigner(FakeApi()).getDetails(request(), TonWallet.WatchOnly(address.toRaw()))
        }

        assertSame(TonKit.WalletError.WatchOnly, failure.exceptionOrNull())
    }

    // Public key

    @Test
    fun addressOfPublicKey() {
        val fullAccess = TonWallet.Seed(seed)

        assertEquals(fullAccess.address, TonKit.address(publicKey))
        assertEquals(fullAccess.address, Address(TonKit.contract(publicKey).address))
        assertEquals(fullAccess.address, TonWallet.PublicKey(publicKey).address)
        assertEquals(fullAccess.publicKey, TonWallet.PublicKey(publicKey).publicKey)
        assertEquals("0:e71f2b5f35e5cd52f7dd471e359e5b15a93fc3b88fd6bc5cccacd9d5afb9fc85", TonKit.address(publicKey).toRaw())
        assertNotEquals(fullAccess.address, TonKit.address(otherPrivateKey.publicKey().key.toByteArray()))

        for (key in listOf(ByteArray(31) { 1 }, ByteArray(33) { 1 }, ByteArray(0))) {
            assertSame(TonKit.SignError.InvalidPublicKey, runCatching { TonKit.address(key) }.exceptionOrNull())
            assertSame(TonKit.SignError.InvalidPublicKey, runCatching { TonKit.contract(key) }.exceptionOrNull())
            assertSame(TonKit.SignError.InvalidPublicKey, runCatching { TonWallet.PublicKey(key) }.exceptionOrNull())
        }
    }

    // TonConnect proof

    @Test
    fun aProofAroundAnOutsideSignature_isTheOneMadeWithTheKey() {
        val domain = ProofDomainEntity("example.com")
        val contractAddress = walletEntity.contract.address

        val viaKey = WalletProof.sign(contractAddress, privateKey, "payload", domain)

        val hash = WalletProof.signingHash(contractAddress, "payload", domain, viaKey.timestamp)
        val signature = privateKey.sign(hash)
        val viaSignature = WalletProof.proof(viaKey.timestamp, "payload", domain, signature)

        assertEquals(32, hash.size)
        assertEquals(viaKey, viaSignature)
        SignatureVerifier.verify(base64(viaKey.signature), hash, publicKey)

        try {
            SignatureVerifier.verify(base64(viaKey.signature), WalletProof.signingHash(contractAddress, "other", domain, viaKey.timestamp), publicKey)
            fail("A proof of another payload must not verify")
        } catch (e: TonKit.SignError) {
            assertSame(TonKit.SignError.InvalidSignature, e)
        }
    }

    // Made by the kit before it had signers: the key 1..32, seqno 7, network time 1700000000,
    // 1.5 TON with the comment "hello", then the whole balance without a comment
    private companion object {
        const val SIGNED =
            "te6ccgEBBAEAuQABRYgBzj5WvmvLmqXvuo48azy2K1J/h3EfrXi5mVmzq19z+QoMAQGcR8GiK5N+1xzW7Bb9rS2fc43Y5nzcVxyz1NRgpJQ8cmDdTpQdhlW+8jhuvRlE+soIyEQwXFEZ7x2y/DYvYgKTCCmpoxdlU/IsAAAABwADAgFoQgBV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1aLLQXgAAAAAAAAAAAAAAAAAAQMAEgAAAABoZWxsbw=="
        const val SIGNED_MAX =
            "te6ccgEBAwEAqQABRYgBzj5WvmvLmqXvuo48azy2K1J/h3EfrXi5mVmzq19z+QoMAQGc3qXmTe2jDYLgSiBDXNUBYXKbW1z6uUzmd77klQ1vVO7ZkBqC9FH2nq8VNbgQykwEanEAQPSpwMx5BXUkhLijBCmpoxdlU/IsAAAABwCAAgBgQgBV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1YAAAAAAAAAAAAAAAAAA"
        const val UNSIGNED =
            "te6ccgEBBAEAuQABRYgBzj5WvmvLmqXvuo48azy2K1J/h3EfrXi5mVmzq19z+QoMAQGcAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACmpoxdlU/IsAAAABwADAgFoQgBV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1dXV1aLLQXgAAAAAAAAAAAAAAAAAAQMAEgAAAABoZWxsbw=="
    }
}
