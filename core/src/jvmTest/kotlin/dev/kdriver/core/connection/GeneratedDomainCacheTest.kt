package dev.kdriver.core.connection

import dev.kdriver.cdp.CDP
import dev.kdriver.cdp.CommandMode
import dev.kdriver.cdp.Domain
import dev.kdriver.cdp.Message
import dev.kdriver.cdp.domain.target
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertNotNull

class GeneratedDomainCacheTest {

    private class FakeCdp(override val generatedDomains: MutableMap<KClass<out Domain>, Domain>) : CDP {
        override val events: Flow<Message.Event> = emptyFlow()
        override val responses: Flow<Message.Response> = emptyFlow()
        override suspend fun callCommand(method: String, parameter: JsonElement?, mode: CommandMode): JsonElement? = null
    }

    /**
     * The interleaving of a concurrent first access: the cache says it holds the domain, then hands back nothing
     * (another thread is resizing it). The getter must build the domain instead of casting null to it.
     */
    @Test
    fun aDomainSeenThenMissedIsBuiltAgain() {
        val torn = object : LinkedHashMap<KClass<out Domain>, Domain>() {
            override fun containsKey(key: KClass<out Domain>): Boolean = true
            override fun get(key: KClass<out Domain>): Domain? = null
        }
        assertNotNull(FakeCdp(torn).target)
    }

    /** Several coroutines reading the same domain for the first time, as a browser's start does. */
    @Test
    fun concurrentFirstAccessesNeverFail() = runBlocking {
        repeat(20_000) {
            val cdp = FakeCdp(mutableMapOf())
            (1..5).map { async(Dispatchers.Default) { cdp.target } }.awaitAll()
        }
    }
}
