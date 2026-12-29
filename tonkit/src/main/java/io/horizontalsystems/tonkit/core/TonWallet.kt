package io.horizontalsystems.tonkit.core

import io.horizontalsystems.tonkit.Address
import org.ton.api.pk.PrivateKeyEd25519
import org.ton.api.pub.PublicKeyEd25519

sealed interface TonWallet {
    val address: Address

    /** The key the wallet contract is made of; null when only the address is known. */
    val publicKey: PublicKeyEd25519?

    data class WatchOnly(val addressStr: String) : TonWallet {
        override val address = Address.parse(this.addressStr)
        override val publicKey: PublicKeyEd25519? = null
    }

    /**
     * The V4R2 wallet of a 32-byte ed25519 public key. The kit builds and estimates its transfers
     * and has them signed by the ISigner each call is given, so it holds no private key.
     */
    class PublicKey(publicKey: ByteArray) : TonWallet {
        override val address: Address = TonKit.address(publicKey)
        override val publicKey: PublicKeyEd25519 = PublicKeyEd25519(publicKey.copyOf())

        override fun equals(other: Any?) = other is PublicKey && other.address == address
        override fun hashCode() = address.hashCode()
    }

    sealed class FullAccess(val privateKey: PrivateKeyEd25519) : TonWallet {
        override val publicKey: PublicKeyEd25519 by lazy { privateKey.publicKey() }
        override val address: Address by lazy {
            Address(TonKit.contract(publicKey.key.toByteArray()).address)
        }
    }

    data class Seed(val seed: ByteArray) : FullAccess(PrivateKeyEd25519(seed))
    data class Mnemonic(val words: List<String>, val passphrase: String = "") : FullAccess(
        PrivateKeyEd25519(
            org.ton.mnemonic.Mnemonic.toSeed(words, passphrase)
        )
    )
}
