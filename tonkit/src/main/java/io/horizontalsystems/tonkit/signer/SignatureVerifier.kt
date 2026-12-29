package io.horizontalsystems.tonkit.signer

import io.horizontalsystems.tonkit.core.TonKit
import org.ton.crypto.Ed25519
import java.math.BigInteger

internal object SignatureVerifier {
    const val PUBLIC_KEY_LENGTH = 32
    const val SIGNATURE_LENGTH = 64

    fun validate(publicKey: ByteArray) {
        if (publicKey.size != PUBLIC_KEY_LENGTH) throw TonKit.SignError.InvalidPublicKey
    }

    fun verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray) {
        validate(publicKey)

        if (signature.size != SIGNATURE_LENGTH) throw TonKit.SignError.InvalidSignatureLength

        // A key or a signature that does not decode makes the library throw rather than answer
        val valid = isCanonical(signature) && try {
            Ed25519.verify(publicKey, message, signature)
        } catch (e: Exception) {
            false
        }

        if (!valid) throw TonKit.SignError.InvalidSignature
    }

    // The library accepts S plus a multiple of the group order, which the network refuses
    private fun isCanonical(signature: ByteArray): Boolean {
        val s = BigInteger(1, signature.copyOfRange(SIGNATURE_LENGTH / 2, SIGNATURE_LENGTH).reversedArray())
        return s < GROUP_ORDER
    }

    private val GROUP_ORDER = BigInteger("7237005577332262213973186563042994240857116359379907606001950938285454250989")
}
