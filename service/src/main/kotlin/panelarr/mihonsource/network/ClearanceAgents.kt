// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.network

import okhttp3.Cookie

/**
 * The user agents that the clearance cookies of one jar are bound to, by cookie and then by who
 * got them: a source and a host. They are written with their cookie and go when it does.
 * Guarded by the jar.
 */
internal class ClearanceAgents(
    private val jar: FileCookieJar,
) {
    private data class Key(
        val name: String,
        val domain: String,
        val path: String,
    )

    private val agents = HashMap<Key, MutableMap<String, String>>()

    /** The agent bound to a clearance cookie of [owner] that hasn't expired. */
    fun of(owner: String): String? = synchronized(jar) { jar.all().firstNotNullOfOrNull { agents[key(it)]?.get(owner) } }

    /**
     * Binds [agent] to [clearance] for [owner], in place of what [owner] had. Cookies that
     * aren't in the jar, or were cleared or imported over since the mark [since], get none.
     */
    fun bind(
        owner: String,
        agent: String,
        clearance: List<Cookie>,
        since: Long,
    ) = synchronized(jar) {
        unbind(setOf(owner))
        val present = jar.all().map(::key).toSet()
        clearance
            .filterNot { jar.outdated(it, since) }
            .map(::key)
            .filter { it in present }
            .forEach { agents.getOrPut(it) { mutableMapOf() }[owner] = agent }
        jar.persist()
    }

    /** Forgets the agents of the owners [predicate] matches. */
    fun forget(predicate: (String) -> Boolean) =
        synchronized(jar) {
            val owners =
                agents.values
                    .flatMap { it.keys }
                    .filter(predicate)
                    .toSet()
            if (owners.isNotEmpty()) {
                unbind(owners)
                jar.persist()
            }
        }

    // What follows is for the jar, which holds its lock and writes the file itself.

    fun read(
        cookie: Cookie,
        bound: Map<String, String>,
    ) {
        if (bound.isNotEmpty()) agents[key(cookie)] = bound.toMutableMap()
    }

    fun written(cookie: Cookie): Map<String, String> = agents[key(cookie)].orEmpty()

    /** [cookie] ran out: a later one of its name starts without an agent. */
    fun expired(cookie: Cookie) {
        agents.remove(key(cookie))
    }

    /** A clearance imported over is another browser's, so the agents bound to it go. */
    fun importedOver(
        incoming: List<Cookie>,
        site: (String) -> String,
    ) {
        val over = incoming.map { it.name to site(it.domain) }.toSet()
        unbind(
            agents
                .filterKeys { (it.name to site(it.domain)) in over }
                .values
                .flatMap { it.keys }
                .toSet(),
        )
    }

    fun retain(cookies: List<Cookie>) {
        agents.keys.retainAll(cookies.map(::key).toSet())
    }

    private fun unbind(owners: Set<String>) {
        agents.values.forEach { it.keys.removeAll(owners) }
        agents.values.removeAll { it.isEmpty() }
    }

    private fun key(cookie: Cookie) = Key(cookie.name, cookie.domain, cookie.path)
}
