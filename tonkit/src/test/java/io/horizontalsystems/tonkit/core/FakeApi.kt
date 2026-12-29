package io.horizontalsystems.tonkit.core

import io.horizontalsystems.tonkit.Address
import io.horizontalsystems.tonkit.api.IApi
import io.tonapi.models.EmulateMessageToWalletRequestParamsInner
import io.tonapi.models.MessageConsequences
import java.math.BigInteger

/** Answers with a fixed seqno and time, and keeps the requests and messages it is given. */
class FakeApi(private val seqno: Int = SEQNO) : IApi {
    class Unused : Exception()

    val calls = mutableListOf<String>()
    val sent = mutableListOf<String>()
    val estimated = mutableListOf<String>()
    val emulated = mutableListOf<String>()

    override suspend fun getAccount(address: Address) = throw Unused()
    override suspend fun getAccountJettonBalances(address: Address) = throw Unused()
    override suspend fun getEvents(address: Address, beforeLt: Long?, startTimestamp: Long?, limit: Int) = throw Unused()
    override suspend fun getJettonInfo(address: Address) = throw Unused()

    override suspend fun getAccountSeqno(address: Address): Int {
        calls += "seqno"
        return seqno
    }

    override suspend fun getAccountSeqno(address: String): Int {
        calls += "seqno"
        return seqno
    }

    override suspend fun getRawTime(): Int {
        calls += "time"
        return NETWORK_TIME
    }

    override suspend fun estimateFee(boc: String, params: List<EmulateMessageToWalletRequestParamsInner>?): BigInteger {
        calls += "estimate"
        estimated += boc
        return BigInteger.TEN
    }

    override suspend fun send(boc: String) {
        calls += "send"
        sent += boc
    }

    override suspend fun emulate(boc: String, testnet: Boolean): MessageConsequences {
        calls += "emulate"
        emulated += boc
        throw Unused()
    }

    companion object {
        const val SEQNO = 7
        const val NETWORK_TIME = 1_700_000_000
    }
}
