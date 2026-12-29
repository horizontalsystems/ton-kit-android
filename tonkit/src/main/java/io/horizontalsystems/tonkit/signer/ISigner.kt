package io.horizontalsystems.tonkit.signer

/**
 * Signs for one TON wallet without handing its key to the kit.
 *
 * - [publicKey]: the 32-byte ed25519 public key of the wallet contract.
 * - [sign]: receives the 32-byte representation hash of the wallet's signing-message cell (the
 *   bytes a TON wallet contract checks the signature against) and returns the 64-byte ed25519
 *   signature `R || S` over exactly these bytes, with no further hashing or prefix. For a
 *   TonConnect proof it receives the 32-byte hash that the ton-proof specification signs, to be
 *   signed the same way. The bytes do not say which of the two they are: a signer that has to
 *   know what it signs learns it from its caller, not from this interface.
 *
 * The kit builds and hashes the message itself and verifies the returned signature against
 * [publicKey] before it sends, stores or returns anything. An exception thrown by the signer,
 * `CancellationException` included, is rethrown unchanged.
 */
interface ISigner {
    val publicKey: ByteArray
    suspend fun sign(message: ByteArray): ByteArray
}
