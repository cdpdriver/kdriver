package dev.kdriver.cdp

val CDP.cdp: CDP
    get() = this

/**
 * The domain [T] already cached on this [CDP], or null.
 *
 * Reads the cache once: a `containsKey` followed by a `get` could see the entry and then miss it while another
 * coroutine fills the cache concurrently, and the cast of that missing value to [T] threw a
 * `NullPointerException`. A miss here only makes the caller build the domain again.
 */
inline fun <reified T : Domain> CDP.getGeneratedDomain(): T? =
    generatedDomains[T::class] as T?

inline fun <reified T : Domain> CDP.cacheGeneratedDomain(domain: T): T {
    generatedDomains[T::class] = domain
    return domain
}
