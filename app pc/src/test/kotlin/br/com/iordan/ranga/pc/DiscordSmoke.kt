package br.com.iordan.ranga.pc

import br.com.iordan.ranga.data.FreeChannels

/**
 * `./gradlew discordSmoke` — manda ao Discord de PC aberto (o da máquina) um
 * canal grátis, depois um canal "da lista" (que tem de aparecer só como "TV ao
 * vivo") e por fim tira o status. Com RANGA_TV_DISCORD_LOG=<arquivo> dá para
 * ler o que o Discord respondeu. Aparece de verdade no perfil por uns segundos.
 */
fun main() {
    DiscordPresence.start(enabled = { true }, showListNames = { false })
    val free = FreeChannels.ALL.first { it.logo != null }
    DiscordPresence.update(
        DiscordPresence.Watching(
            key = free.key, title = free.name, subtitle = null, logo = free.logo, isLive = true,
            sinceMs = System.currentTimeMillis(), genericLive = "TV ao vivo", genericVod = "Filme ou série",
        ),
    )
    Thread.sleep(8_000)
    DiscordPresence.update(
        DiscordPresence.Watching(
            key = "live:123", title = "Canal Pago HD", subtitle = "Jogo", logo = "https://example.com/x.png", isLive = true,
            sinceMs = System.currentTimeMillis(), genericLive = "TV ao vivo", genericVod = "Filme ou série",
        ),
    )
    Thread.sleep(8_000)
    DiscordPresence.update(null)
    Thread.sleep(3_000)
}
