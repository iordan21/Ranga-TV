package br.com.iordan.ranga.pc

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * "Assistindo Ranga TV" no perfil do Discord: o Rich Presence.
 *
 * O Discord de PC aberto escuta num cano local do Windows
 * (`\\.\pipe\discord-ipc-0`); nada sai pela internet daqui. Cada mensagem é
 * `[op uint32][tamanho uint32][JSON]` em little-endian: op 0 apresenta o app
 * (com o ID dele no Developer Portal), op 1 é um comando. É o mesmo protocolo
 * do Ranga YTM (src/discord.cpp lá), sem biblioteca.
 *
 * **O que aparece, de propósito:** os canais grátis oficiais (aba Grátis,
 * chave `free:`) mostram nome e logo. Da lista IPTV da pessoa, só "TV ao vivo"
 * ou "Filme ou série", sem o nome — uma lista pirata anunciaria no perfil
 * "Assistindo Premiere pelo Ranga TV", e isso queima a pessoa e o nome Ranga.
 * Quem quiser o nome liga em Configurações, por conta própria.
 *
 * Tudo numa thread própria: Discord fechado ou lento não pode travar a tela.
 * Ao fechar o app, o cano fecha e o Discord tira o status sozinho.
 */
object DiscordPresence {

    /** O app "Ranga TV" no Developer Portal (conta do Iordan). Não é segredo. */
    private const val CLIENT_ID = "1583683232023715902"

    /** O que a tela de player está mostrando. */
    data class Watching(
        val key: String,
        val title: String,
        val subtitle: String?,
        val logo: String?,
        val isLive: Boolean,
        /**
         * Ao vivo: quando começou a ver. Filme e série: o "começo" da mídia no
         * relógio (agora menos a posição), para o Discord desenhar a barra.
         */
        val sinceMs: Long,
        val durationMs: Long = 0,
        /** Os textos genéricos, já no idioma da pessoa. */
        val genericLive: String,
        val genericVod: String,
    )

    @Volatile private var desired: Watching? = null
    @Volatile private var enabled: () -> Boolean = { true }
    @Volatile private var showListNames: () -> Boolean = { false }
    private val wake = ArrayBlockingQueue<Unit>(1)
    private var thread: Thread? = null

    @Volatile private var pipe: RandomAccessFile? = null
    private var nonce = 0

    fun start(enabled: () -> Boolean, showListNames: () -> Boolean) {
        if (thread != null) return
        this.enabled = enabled
        this.showListNames = showListNames
        thread = Thread(::loop, "discord-presence").apply { isDaemon = true; start() }
    }

    /** null: nada tocando (saiu do player). */
    fun update(watching: Watching?) {
        desired = watching
        wake.offer(Unit)
    }

    /** Configuração mudou: manda de novo. */
    fun refresh() = wake.offer(Unit)

    // ------------------------------------------------------------- interno

    private fun loop() {
        var shown: String? = null // o último JSON de atividade mandado ("null" = nada)
        var nextTry = 0L
        while (true) {
            wake.poll(5, TimeUnit.SECONDS)
            val want = if (enabled()) desired?.let(::activity) else null
            val target = want?.toString() ?: "null"
            if (pipe == null) {
                shown = null
                if (target == "null" || System.currentTimeMillis() < nextTry) continue
                if (!connect()) {
                    nextTry = System.currentTimeMillis() + 15_000 // Discord fechado: tenta depois
                    continue
                }
            }
            if (target == shown) continue
            if (send(1, setActivity(target)) != null) shown = target
        }
    }

    private fun connect(): Boolean {
        // O Discord pega o primeiro número livre de 0 a 9 (normal e PTB juntos).
        pipe = (0..9).firstNotNullOfOrNull { i ->
            runCatching { RandomAccessFile("\\\\.\\pipe\\discord-ipc-$i", "rw") }.getOrNull()
        } ?: return false
        val answer = send(0, """{"v":1,"client_id":"$CLIENT_ID"}""")
        if (answer?.contains("\"READY\"") != true) {
            close()
            return false
        }
        return true
    }

    /**
     * Manda e lê a resposta, na mesma thread e nessa ordem. Ler e escrever ao
     * mesmo tempo não dá: o cano aberto pelo Java é síncrono, e uma leitura
     * esperando trava a escrita até o Discord desistir ("Handshake timeout" —
     * foi o que a primeira versão, com uma thread só para ler, recebeu). O
     * Discord responde toda mensagem, então a leitura logo depois não fica
     * presa. Devolve a resposta, ou null se o cano caiu.
     */
    private fun send(op: Int, json: String): String? {
        val io = pipe ?: return null
        log("-> $json")
        val bytes = json.toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(8 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(op).putInt(bytes.size).put(bytes).array()
        return try {
            io.write(frame)
            val header = ByteArray(8).also(io::readFully)
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val answerOp = buffer.int
            val size = buffer.int
            require(size in 0..65_536)
            val body = ByteArray(size).also(io::readFully).toString(Charsets.UTF_8)
            log("<- $body")
            if (answerOp == 2) { // o Discord fechou (recusou, ou saiu)
                close()
                null
            } else body
        } catch (_: Exception) {
            close()
            null
        }
    }

    /** Teste: RANGA_TV_DISCORD_LOG=<arquivo> guarda o que vai e o que o Discord responde. */
    private fun log(line: String) {
        val path = System.getenv("RANGA_TV_DISCORD_LOG") ?: return
        runCatching { java.io.File(path).appendText(line + "\n") }
    }

    private fun close() {
        val old = pipe ?: return
        pipe = null
        runCatching { old.close() }
    }

    private fun setActivity(activity: String): String =
        """{"cmd":"SET_ACTIVITY","args":{"pid":${ProcessHandle.current().pid()},"activity":$activity},"nonce":"${++nonce}"}"""

    private fun activity(w: Watching): JsonObject {
        val official = w.key.startsWith("free:")
        val named = official || showListNames()
        return buildJsonObject {
            put("type", 3) // "Assistindo"
            // 2: a lista de membros mostra o canal no lugar de "Ranga TV".
            put("status_display_type", if (named) 2 else 0)
            put("details", fit(if (named) w.title else if (w.isLive) w.genericLive else w.genericVod))
            if (named) w.subtitle?.takeIf { it.isNotBlank() && it != w.title }?.let { put("state", fit(it)) }
            putJsonObject("timestamps") {
                put("start", w.sinceMs)
                if (!w.isLive && w.durationMs > 0) put("end", w.sinceMs + w.durationMs)
            }
            val logo = w.logo?.takeIf { named && it.startsWith("https://") && it.length <= 256 }
            if (logo != null) {
                putJsonObject("assets") {
                    put("large_image", logo)
                    put("large_text", fit(w.title))
                }
            }
        }
    }

    /** O Discord recusa texto com mais de 128 bytes ou menos de 2. */
    private fun fit(text: String): JsonPrimitive {
        var out = text.trim()
        while (out.toByteArray(Charsets.UTF_8).size > 128) out = out.dropLast(1)
        if (out.length < text.trim().length) out = out.dropLast(3) + "..."
        while (out.length < 2) out += " "
        return JsonPrimitive(out)
    }
}
