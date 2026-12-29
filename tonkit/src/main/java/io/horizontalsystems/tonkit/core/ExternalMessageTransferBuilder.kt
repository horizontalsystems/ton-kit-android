package io.horizontalsystems.tonkit.core

import com.tonapps.blockchain.ton.contract.BaseWalletContract
import io.horizontalsystems.tonkit.signer.ISigner
import io.horizontalsystems.tonkit.signer.SignatureVerifier
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ton.bitstring.BitString
import org.ton.cell.Cell
import org.ton.contract.wallet.WalletTransfer

/**
 * The external message of a wallet transfer in three steps, so that the signature can be made
 * outside the kit: the signing message ("transfer"), its hash, and the message assembled around
 * a signature.
 */
internal object ExternalMessageTransferBuilder {

    fun transfer(contract: BaseWalletContract, seqno: Int, validUntil: Long, gifts: List<WalletTransfer>): Cell {
        return contract.createTransferUnsignedBody(
            validUntil = validUntil,
            seqno = seqno,
            gifts = gifts.toTypedArray()
        )
    }

    /** The bytes a wallet signs: the representation hash of the signing-message cell. */
    fun signingHash(transfer: Cell): ByteArray {
        return transfer.hash()
    }

    fun externalMessage(contract: BaseWalletContract, seqno: Int, transfer: Cell, signature: ByteArray): Cell {
        val signedBody = contract.signedBody(BitString(signature), transfer)
        return contract.createTransferMessageCell(contract.address, seqno, signedBody)
    }

    /**
     * Has [signer] sign the hash of [transfer] and assembles the message only when the signature
     * is valid for [publicKey], the key [contract] was built with. The caller reads the signer's
     * key once and passes it here, so the key the wallet is built for is the key that is verified.
     */
    suspend fun externalMessage(
        contract: BaseWalletContract,
        seqno: Int,
        transfer: Cell,
        signer: ISigner,
        publicKey: ByteArray,
    ): Cell {
        SignatureVerifier.validate(publicKey)

        val hash = signingHash(transfer)

        // A call cancelled on the way here does not ask the signer
        currentCoroutineContext().ensureActive()
        val signature = signer.sign(hash.copyOf()).copyOf()
        // The signer may have taken long; a call cancelled meanwhile gets no message to send, and
        // is told so whatever the signer returned
        currentCoroutineContext().ensureActive()

        SignatureVerifier.verify(signature, hash, publicKey)

        return externalMessage(contract, seqno, transfer, signature)
    }
}
