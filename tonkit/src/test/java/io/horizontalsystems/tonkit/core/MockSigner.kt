package io.horizontalsystems.tonkit.core

import io.horizontalsystems.tonkit.signer.ISigner
import org.ton.api.pk.PrivateKeyEd25519

/** Keeps what it is asked to sign and answers with [result]. */
class MockSigner(
    override val publicKey: ByteArray,
    private val result: suspend (ByteArray) -> ByteArray,
) : ISigner {
    class Failure : Exception()

    val messages = mutableListOf<ByteArray>()

    /** Signs like the private-key path does, optionally over something else than it was asked to. */
    constructor(
        publicKey: ByteArray,
        privateKey: PrivateKeyEd25519,
        transform: (ByteArray) -> ByteArray = { it },
    ) : this(publicKey, { privateKey.sign(transform(it)) })

    override suspend fun sign(message: ByteArray): ByteArray {
        messages += message.copyOf()
        return result(message)
    }
}
