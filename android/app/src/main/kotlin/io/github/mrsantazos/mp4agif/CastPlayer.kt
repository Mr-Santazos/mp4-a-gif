package io.github.mrsantazos.mp4agif

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Una tele de la red. dlna: solo en las que no se manejan con Google Cast. */
data class CastDevice(val id: String, val name: String, val model: String, val host: String, val port: Int, val dlna: DlnaUrls? = null)

/** Algo de la lista. source: la ruta de un archivo de la app, o la dirección content:// de uno del móvil. */
class CastItem(val id: String, val kind: String, val title: String, val type: String, val source: String) {
    @Volatile var error: String? = null
    /** Todavía se está descargando. */
    @Volatile var pending = false

    companion object {
        const val VIDEO = "video"
        const val IMAGE = "image"
        /** GIF y PNG animados. */
        const val ANIMATION = "gif"
    }
}

/** Algo que ya se puede mandar a la tele. path: su dirección en [MediaServer]. */
data class CastReady(val path: String, val type: String)

/** Lleva la lista y la va enseñando en la tele. El móvil decide cuándo pasar a lo siguiente. */
class CastPlayer(private val source: Source) {
    interface Source {
        /**
         * Deja algo listo para la tele y avisa con done, desde cualquier hilo.
         * urgent: hace falta ya. convert: la tele no ha podido con el original.
         */
        fun prepare(item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, done: (Result<CastReady>) -> Unit)
        /** Ya no hace falta nada de lo que se estuviera preparando. */
        fun cancel()
        val port: Int
        /** Ha cambiado algo que se enseña. */
        fun changed()
    }

    enum class Phase { OFF, CONNECTING, PREPARING, LOADING, PLAYING, BUFFERING, PAUSED }

    /** Lo que se enseña en la pantalla y en la notificación. */
    data class State(
        val phase: Phase, val device: CastDevice?, val item: CastItem?, val index: Int, val total: Int,
        val time: Double, val duration: Double?, val volume: Double?, val message: String?, val revision: Int,
    )

    private val items = ArrayList<CastItem>()
    private var revision = 0
    private var phase = Phase.OFF
    private var device: CastDevice? = null
    private var connection: TvLink? = null
    private var ready = false
    /** Se ha llegado a conectar con esta tele desde que se le dio a reproducir. */
    private var reached = false
    private var current: CastItem? = null
    /** Cambia con cada cosa que se manda, para no hacer caso de lo que llegue tarde. */
    private var turn = 0
    /** La dirección de lo último que se ha mandado. */
    private var sent = ""
    private var failures = 0
    private var retries = 0
    private val converted = HashSet<String>()
    private var message: String? = null
    private var time = 0.0
    private var timeAt = 0L
    private var duration: Double? = null
    private var volume: Double? = null
    private var timer: ScheduledFuture<*>? = null
    private var poll: ScheduledFuture<*>? = null
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "cast-clock").apply { isDaemon = true } }
    private val network = Executors.newCachedThreadPool { Thread(it, "cast-connect").apply { isDaemon = true } }

    /** Segundos que se ve cada foto. */
    var seconds = 10
        @Synchronized get
        @Synchronized set(value) {
            field = value.coerceIn(1, 3600)
            if (phase == Phase.PLAYING && current?.kind == CastItem.IMAGE) startTimer()
        }
    var repeat = false
        @Synchronized get
        @Synchronized set(value) {
            field = value
            if (phase == Phase.PLAYING && current?.kind == CastItem.IMAGE) startTimer()
        }

    @Synchronized fun list(): List<CastItem> = items.toList()

    @Synchronized fun state() = State(
        phase, device, current, items.indexOf(current), items.size, position(), duration, volume, message, revision
    )

    @Synchronized fun add(new: List<CastItem>) {
        items += new
        // si lo último de la lista era una foto, se había quedado fija
        if (phase == Phase.PLAYING && current?.kind == CastItem.IMAGE && timer == null) startTimer()
        listChanged()
    }

    /** Ha cambiado algo de un elemento, por ejemplo que ya se ha descargado. */
    @Synchronized fun listChanged() {
        revision++
        source.changed()
    }

    /** Cambia un elemento por otro con el mismo id. Devuelve false si ya no está en la lista. */
    @Synchronized fun replace(old: CastItem, new: CastItem): Boolean {
        val index = items.indexOf(old)
        if (index < 0) return false
        items[index] = new
        new.pending = false
        if (current === old) current = new
        listChanged()
        return true
    }

    @Synchronized fun remove(id: String) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        val item = items.removeAt(index)
        converted -= id
        if (item === current && phase != Phase.OFF) {
            if (items.isEmpty()) stop() else start(items[if (index < items.size) index else 0])
        }
        listChanged()
    }

    @Synchronized fun clear() {
        items.clear()
        converted.clear()
        stop()
        listChanged()
    }

    @Synchronized fun move(id: String, by: Int) {
        val from = items.indexOfFirst { it.id == id }
        val to = from + by
        if (from < 0 || to !in items.indices) return
        items.add(to, items.removeAt(from))
        if (phase == Phase.PLAYING && current?.kind == CastItem.IMAGE) startTimer()
        listChanged()
    }

    /** Empieza por ese elemento, o por el primero si no se dice ninguno. */
    @Synchronized fun play(on: CastDevice, id: String? = null) {
        val item = items.firstOrNull { it.id == id } ?: items.firstOrNull() ?: return
        failures = 0
        retries = 0
        message = null
        items.forEach { it.error = null }
        revision++
        if (phase != Phase.OFF && on.id == device?.id) {
            if (ready) start(item) else current = item
            return source.changed()
        }
        if (phase != Phase.OFF) stop()
        volume = null
        reached = false
        device = on
        current = item
        time = 0.0
        connect(on)
    }

    @Synchronized fun next() = skip(1)
    @Synchronized fun previous() = skip(-1)

    @Synchronized fun pause() {
        if (phase != Phase.PLAYING && phase != Phase.BUFFERING) return
        // una foto no se pausa en la tele: basta con no pasar a la siguiente
        if (current?.kind == CastItem.IMAGE) {
            stopTimer()
        } else {
            connection?.pause()
            hold(position())
        }
        phase = Phase.PAUSED
        source.changed()
    }

    @Synchronized fun resume() {
        if (phase != Phase.PAUSED) return
        phase = Phase.PLAYING
        hold(time)
        if (current?.kind == CastItem.IMAGE) startTimer() else connection?.play()
        source.changed()
    }

    @Synchronized fun seek(to: Double) {
        if (current?.kind == CastItem.IMAGE || phase != Phase.PLAYING && phase != Phase.PAUSED && phase != Phase.BUFFERING) return
        connection?.seek(to)
        hold(to)
        source.changed()
    }

    @Synchronized fun setVolume(level: Double) {
        volume = level.coerceIn(0.0, 1.0)
        connection?.volume(level)
    }

    /** Deja la tele libre. why: el motivo, si no lo ha pedido la persona. */
    @Synchronized fun stop(why: String? = null) {
        turn++
        stopTimer()
        poll?.cancel(false)
        connection?.stop()
        connection = null
        ready = false
        phase = Phase.OFF
        current = null
        duration = null
        hold(0.0)
        message = why
        source.cancel()
        source.changed()
    }

    private fun skip(by: Int) {
        if (phase == Phase.OFF || items.isEmpty()) return
        val to = items.indexOf(current) + by
        failures = 0
        val item = items[if (repeat) Math.floorMod(to, items.size) else to.coerceIn(0, items.size - 1)]
        if (!ready) current = item else start(item)
        source.changed()
    }

    private fun connect(to: CastDevice) {
        phase = Phase.CONNECTING
        ready = false
        val mine = ++turn
        val link = if (to.dlna != null) DlnaConnection(to.dlna, events) else CastConnection(to.host, to.port, events)
        connection = link
        source.changed()
        network.execute {
            try {
                link.open()
                // por si nadie contesta después de conectar
                later(LAUNCH_SECONDS) { if (connection === link && !ready) lost(link) }
            } catch (_: Exception) {
                later(0) { if (turn == mine) lost(link) }
            }
        }
    }

    private fun later(seconds: Long, task: () -> Unit) = clock.schedule({ synchronized(this) { task() } }, seconds, TimeUnit.SECONDS)

    private fun lost(link: TvLink) {
        if (link !== connection) return
        link.stop()
        val to = device ?: return
        stopTimer()
        poll?.cancel(false)
        if (++retries > if (reached) MAX_RETRIES else 1) return stop(if (reached) LOST else UNREACHABLE)
        // un corte breve del wifi: vuelve a intentarlo y sigue por donde iba
        hold(position())
        phase = Phase.CONNECTING
        ready = false
        val mine = ++turn
        source.changed()
        later(RETRY_SECONDS) { if (turn == mine) connect(to) }
    }

    private fun start(item: CastItem, at: Double = 0.0) {
        val to = device ?: return
        val mine = ++turn
        stopTimer()
        current = item
        phase = Phase.PREPARING
        duration = null
        hold(at)
        source.changed()
        if (item.pending) return failed("Todavía se está descargando.")
        source.prepare(item, to, seconds, urgent = true, convert = item.id in converted) { result ->
            synchronized(this) {
                if (turn != mine) return@prepare
                val media = result.getOrElse { return@prepare failed((it as? IOException)?.message ?: "No se ha podido abrir.") }
                val link = connection ?: return@prepare
                phase = Phase.LOADING
                source.changed()
                // con el número, la dirección cambia aunque se repita: así se distingue de la vez anterior
sent = "http://${link.localAddress}:${source.port}${media.path.replaceFirst("/", "/$mine/")}"
                link.load(Media(sent, media.type, item.title.takeIf { item.kind == CastItem.VIDEO }), at)
                later(LOAD_SECONDS) { if (turn == mine && phase == Phase.LOADING) rejected() }
            }
        }
    }

    /** La tele no puede con el archivo: si es un vídeo, se convierte y se vuelve a probar. */
    private fun rejected() {
        val item = current ?: return
        if (item.kind == CastItem.VIDEO && converted.add(item.id)) start(item) else failed("La tele no puede abrirlo.")
    }

    private fun failed(why: String) {
        val item = current ?: return
        item.error = why
        phase = Phase.PREPARING // lo que la tele siga contando de esto ya no importa
        revision++
        val index = items.indexOf(item)
        if (++failures >= items.size) return stop("No se ha podido enseñar nada de la lista.")
        if (index == items.size - 1 && !repeat) return stop("«${item.title}» no se ha podido enseñar.")
        // en otro turno: con muchos fallos seguidos, llamarse a sí mismo acabaría mal
        val mine = ++turn
        later(0) { if (turn == mine) start(items[(index + 1) % items.size]) }
    }

    private fun finished() {
        val item = current ?: return
        val index = items.indexOf(item)
        when {
            index < items.size - 1 -> start(items[index + 1])
            repeat -> start(items.first())
            // lo último se queda en la tele hasta que se pare, salvo que sea un vídeo
            item.kind == CastItem.ANIMATION -> start(item)
            item.kind == CastItem.VIDEO -> stop()
        }
    }

    private fun startTimer() {
        stopTimer()
        val index = items.indexOf(current)
        if (items.size == 1 || index == items.size - 1 && !repeat) return
        val mine = turn
        timer = later(seconds.toLong()) { if (turn == mine) finished() }
    }

    private fun stopTimer() {
        timer?.cancel(false)
        timer = null
    }

    private fun hold(at: Double) {
        time = at
        timeAt = System.nanoTime()
    }

    private fun position(): Double =
        if (phase != Phase.PLAYING || current?.kind == CastItem.IMAGE) time
        else (time + (System.nanoTime() - timeAt) / 1e9).coerceAtMost(duration ?: Double.MAX_VALUE)

    private fun shown() {
        failures = 0
        retries = 0
        val index = items.indexOf(current)
        val next = items.getOrNull(index + 1) ?: items.firstOrNull().takeIf { repeat }
        // se adelanta lo siguiente, para que no haya esperas entre uno y otro
        val to = device
        if (next != null && next !== current && !next.pending && to != null) {
            source.prepare(next, to, seconds, urgent = false, convert = next.id in converted) {}
        }
    }

    private val events = object : TvLink.Listener {
        private fun mine(link: TvLink, task: () -> Unit) = synchronized(this@CastPlayer) { if (link === connection) task() }

        override fun onReady(link: TvLink) = mine(link) {
            ready = true
            reached = true
            poll?.cancel(false)
            poll = clock.scheduleWithFixedDelay({ link.askState() }, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS)
            val item = current?.takeIf { it in items } ?: items.firstOrNull()
            if (item == null) stop() else start(item, if (item.kind == CastItem.VIDEO) time else 0.0)
        }

        override fun onMedia(link: TvLink, url: String, state: MediaState) = mine(link) {
            if (url != sent) return@mine
            if (phase == Phase.PREPARING || phase == Phase.CONNECTING || phase == Phase.OFF) return@mine // aún habla de lo anterior
            if (state.player == "IDLE" && state.idleReason == "ERROR") return@mine rejected()
            if (current?.kind == CastItem.IMAGE) {
                if (phase != Phase.LOADING) return@mine
                phase = Phase.PLAYING
                startTimer()
                shown()
                return@mine source.changed()
            }
            state.duration?.let { duration = it }
            state.time?.let(::hold)
            val first = phase == Phase.LOADING
            when (state.player) {
                "PLAYING" -> phase = Phase.PLAYING
                "PAUSED" -> phase = Phase.PAUSED
                "BUFFERING", "LOADING" -> if (!first) phase = Phase.BUFFERING
                "IDLE" -> when (state.idleReason) {
                    "FINISHED" -> return@mine finished()
                    "CANCELLED" -> return@mine stop()
                }
            }
            if (first && phase != Phase.LOADING) shown()
            source.changed()
        }

        override fun onFailed(link: TvLink, url: String) = mine(link) {
            if (url == sent && phase != Phase.PREPARING && phase != Phase.CONNECTING && phase != Phase.OFF) rejected()
        }

        override fun onDenied(link: TvLink) = mine(link) { stop(DENIED) }

        override fun onVolume(link: TvLink, level: Double) = mine(link) {
            volume = level
        }

        override fun onClosed(link: TvLink, taken: Boolean) = mine(link) {
            if (taken) stop(TAKEN) else lost(link)
        }
    }

    private companion object {
        const val POLL_SECONDS = 5L
        const val LAUNCH_SECONDS = 20L
        const val LOAD_SECONDS = 40L
        const val RETRY_SECONDS = 2L
        const val MAX_RETRIES = 3
        const val UNREACHABLE = "No se ha podido conectar con la tele. Comprueba que está encendida y en el mismo wifi que el móvil."
        const val DENIED = "La tele no ha dado permiso al móvil. Vuelve a intentarlo y acéptalo en su pantalla. Si no pregunta, búscalo en los ajustes de la tele, en la conexión de dispositivos externos."
        const val LOST = "Se ha perdido la conexión con la tele."
        const val TAKEN = "La tele ha dejado de mostrar la lista: se ha parado desde otro sitio o la está usando otra app."
    }
}
