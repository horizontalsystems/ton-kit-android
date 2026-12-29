package io.horizontalsystems.tonkit.signer

import org.ton.api.pk.PrivateKeyEd25519

/** The signer behind the deprecated private-key API: the wallet's ed25519 private key. */
internal class SecretKeySigner(private val privateKey: PrivateKeyEd25519) : ISigner {
    override val publicKey: ByteArray
        get() = privateKey.publicKey().key.toByteArray()

    override suspend fun sign(message: ByteArray): ByteArray = privateKey.sign(message)
}
