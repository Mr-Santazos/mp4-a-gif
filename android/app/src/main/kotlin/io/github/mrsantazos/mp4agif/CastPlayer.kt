package io.github.mrsantazos.mp4agif

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Una tele de la red. dlna: solo en las que no se manejan con Google Cast. */
data class CastDevice(val id: String, val name: String, val model: String, val host: String, val port: Int, val dlna: DlnaUrls? = null)

/** Algo de la lista. source: la ruta de un archivo de la app, o la dirección content:// de uno del móvil. */
class CastItem(val id: String, val kind: String, val title: String, val type: String, val source: String) {
    @Volatile var error: String? = null
    /** Todavía se está descargando. */
    @Volatile var pending = false
    /** Con qué zoom y a qué velocidad se enseña. Se guarda con la lista. */
    @Volatile var look = Look.PLAIN

    fun copy() = CastItem(id, kind, title, type, source).also { it.look = look }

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
         * seconds: cuánto tiene que durar por lo menos un GIF, a base de vueltas enteras. urgent: hace falta ya. convert: la tele no ha podido con el original.
         * Lo urgente deja sin efecto lo que se estuviera preparando de otra cosa, o de otra forma.
         */
        fun prepare(item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, look: Look, done: (Result<CastReady>) -> Unit)
        /** Ya no hace falta nada de lo que se estuviera preparando. */
        fun cancel()
        val port: Int
        /** Ha cambiado algo que se enseña. */
        fun changed()
        /** Ha cambiado el zoom o la velocidad de algo de la lista. */
        fun lookChanged() = Unit
    }

    enum class Phase { OFF, CONNECTING, PREPARING, LOADING, PLAYING, BUFFERING, PAUSED }

    /** Lo que se enseña en la pantalla y en la notificación. */
    data class State(
        val phase: Phase, val device: CastDevice?, val item: CastItem?, val index: Int, val total: Int,
        val time: Double, val duration: Double?, val volume: Double?, val message: String?, val revision: Int,
        val zoom: Zoom, val speed: Double, val changing: Boolean, val changeFailed: Boolean,
        /** Hasta dónde se puede subir el volumen sin aceptar el aviso. */
        val volumeLimit: Double,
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
    /** Lo que hay en la tele es una imagen fija: no termina sola. */
    private var still = false
    /** Cambia con cada cosa que se manda, para no hacer caso de lo que llegue tarde. */
    private var turn = 0
    /** La dirección de lo último que se ha mandado. */
    private var sent = ""
    /** Cómo es lo que hay en la tele, que puede no ser aún lo que se ha pedido. */
    private var shownLook = Look.PLAIN
    /** Se está preparando otro zoom u otra velocidad; mientras, la tele sigue con lo que tenía. */
    private var changing = false
    private var changeFailed = false
    private var changeTurn = 0
    /** Estaba en pausa al hacer el cambio. */
    private var pauseNext = false
    private var failures = 0
    private var retries = 0
    private val converted = HashSet<String>()
    private var message: String? = null
    private var time = 0.0
    private var timeAt = 0L
    private var seekAt = System.nanoTime() - SEEK_DELAY
    private var duration: Double? = null
    /** El volumen que tiene que tener la tele: el de por defecto, o el que se haya puesto a mano. */
    private var volume = DEFAULT_VOLUME
    /** La tele deja cambiar el volumen. */
    private var hasVolume = false
    /** Se ha aceptado pasar de [LOUD]. Vale hasta que se baja de ahí o se para. */
    private var loud = false
    private var volumeAt = 0L
    private var volumeFixes = 0
    /** Cuándo empezó a verse lo que hay en la tele. */
    private var shownAt = 0L
    private var timer: ScheduledFuture<*>? = null
    private var poll: ScheduledFuture<*>? = null
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "cast-clock").apply { isDaemon = true } }
    private val network = Executors.newCachedThreadPool { Thread(it, "cast-connect").apply { isDaemon = true } }

    /** Segundos que se ve cada foto. */
    var seconds = 10
        @Synchronized get
        @Synchronized set(value) {
            field = value.coerceIn(1, 3600)
            if (phase == Phase.PLAYING && still) startTimer()
        }
    var repeat = false
        @Synchronized get
        @Synchronized set(value) {
            field = value
            if (phase == Phase.PLAYING && still) startTimer()
        }

    @Synchronized fun list(): List<CastItem> = items.toList()

    @Synchronized fun state() = State(
        phase, device, current, items.indexOf(current), items.size, position(), duration, volume.takeIf { hasVolume }, message, revision, (current?.look ?: Look.PLAIN).zoom, (current?.look ?: Look.PLAIN).speed, changing, changeFailed, volumeLimit()
    )

    @Synchronized fun add(new: List<CastItem>) {
        items += new
        // si lo último de la lista era una foto, se había quedado fija
        if (phase == Phase.PLAYING && still && timer == null) startTimer()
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
        new.look = old.look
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

    /** Cambia la lista por otra. Si la tele está en marcha, sigue con la nueva desde el principio. */
    @Synchronized fun open(new: List<CastItem>) {
        items.clear()
        converted.clear()
        items += new
        failures = 0
        message = null
        when {
            phase == Phase.OFF -> Unit
            items.isEmpty() -> stop()
            ready -> start(items.first())
            else -> { current = items.first(); hold(0.0) }
        }
        listChanged()
    }

    @Synchronized fun move(id: String, by: Int) {
        val from = items.indexOfFirst { it.id == id }
        val to = from + by
        if (from < 0 || to !in items.indices) return
        items.add(to, items.removeAt(from))
        if (phase == Phase.PLAYING && still) startTimer()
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
        volume = DEFAULT_VOLUME
        loud = false
        hasVolume = false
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
        if (still) {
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
        if (still) startTimer() else connection?.play()
        source.changed()
    }

    @Synchronized fun seek(to: Double) {
        if (still || phase != Phase.PLAYING && phase != Phase.PAUSED && phase != Phase.BUFFERING) return
        connection?.seek(to)
        hold(to)
        seekAt = System.nanoTime()
        source.changed()
    }

    /** Salta esos segundos hacia delante, o hacia atrás si son negativos. */
    @Synchronized fun jump(by: Double) {
        val end = duration?.let { it - 1 } ?: Double.MAX_VALUE
        seek((position() + by).coerceAtMost(end).coerceAtLeast(0.0))
    }

    /** Acerca lo que se está viendo. */
    @Synchronized fun zoom(to: Zoom) = change { it.copy(zoom = to) }

    /** Cambia la velocidad del vídeo o GIF que se está viendo. */
    @Synchronized fun speed(to: Double) {
        if (!still) change { it.copy(speed = Look.speed(to)) }
    }

    /** La tele no cambia hasta que está listo, y sigue por donde iba. El elemento se queda así para las próximas veces. */
    private fun change(how: (Look) -> Look) {
        val item = current ?: return
        val on = device ?: return
        val look = how(item.look)
        if (phase == Phase.OFF || phase == Phase.CONNECTING || look == item.look && !changeFailed) return
        val at = sourceTime()
        setLook(item, look)
        changeFailed = false
        if (phase == Phase.PREPARING) return start(item, at)
        val mine = ++changeTurn
        changing = true
        stopTimer() // que la foto no se vaya mientras se le hace zoom
        source.changed()
        source.prepare(item, on, loopsFor(item), urgent = true, convert = item.id in converted, look = look) { result ->
            synchronized(this) {
                if (changeTurn != mine) return@prepare
                changing = false
                val media = result.getOrNull()
                if (media == null) {
                    setLook(item, shownLook)
                    changeFailed = true
                    if (still && phase == Phase.PLAYING) startTimer()
                    return@prepare source.changed()
                }
                pauseNext = phase == Phase.PAUSED || pauseNext && phase == Phase.LOADING
                // un GIF vuelve a empezar, para que se vea entero
                val from = if (item.kind == CastItem.VIDEO) sourceTime() else 0.0
                turn++
                show(item, media, from)
            }
        }
    }

    private fun setLook(item: CastItem, look: Look) {
        item.look = look
        listChanged()
        source.lookChanged()
    }

    /** Por dónde va en el original, que con otra velocidad no es lo que dice la tele. */
    private fun sourceTime() = position() * shownLook.speed

    /** Sin haber aceptado el aviso, no pasa de [LOUD], o de lo que ya tenga si se ha subido con el mando. */
    private fun volumeLimit() = if (loud) 1.0 else maxOf(LOUD, volume)

    /** Se ha aceptado el aviso de volumen alto. No lo sube: solo deja hacerlo. */
    @Synchronized fun allowLoud() {
        if (phase != Phase.OFF) loud = true
    }

    @Synchronized fun setVolume(level: Double) {
        volume = level.coerceIn(0.0, volumeLimit())
        if (volume < LOUD) loud = false
        volumeFixes = 0
        applyVolume()
    }

    private fun applyVolume() {
        volumeAt = System.nanoTime()
        connection?.volume(volume)
    }

    /**
     * La tele dice qué volumen tiene. Si no es el que toca, puede que alguien haya usado el mando, y entonces se respeta;
     * o que lo haya cambiado ella sola, como hacen algunas al pasar de una cosa a otra, y entonces se vuelve a poner.
     */
    private fun volumeIs(level: Double) {
        hasVolume = true
        val change = level - volume
        if (abs(change) < 0.006) {
            volumeFixes = 0
            return
        }
        val now = System.nanoTime()
        if (now - volumeAt < VOLUME_DELAY) return // aún no ha hecho caso de lo último
        val settled = (phase == Phase.PLAYING || phase == Phase.PAUSED) && now - shownAt > VOLUME_SETTLE
        val byHand = if (settled) change < VOLUME_JUMP else ready && abs(change) < VOLUME_STEP
        // si no hace caso, tampoco se insiste para siempre
        if (byHand || volumeFixes >= MAX_VOLUME_FIXES) {
            volume = level
        } else {
            volumeFixes++
            applyVolume()
        }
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
        loud = false
        endChange()
        shownLook = Look.PLAIN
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

    /** at: por dónde empezar, en el original. */
    private fun start(item: CastItem, at: Double = 0.0) {
        val to = device ?: return
        val mine = ++turn
        stopTimer()
        endChange()
        current = item
        still = item.kind == CastItem.IMAGE
        phase = Phase.PREPARING
        duration = null
        shownLook = item.look
        hold(at / shownLook.speed)
        source.changed()
        if (item.pending) return failed("Todavía se está descargando.")
        source.prepare(item, to, loopsFor(item), urgent = true, convert = item.id in converted, look = shownLook) { result ->
            synchronized(this) {
                if (turn != mine) return@prepare
                val media = result.getOrElse { return@prepare failed((it as? IOException)?.message ?: "No se ha podido abrir.") }
                show(item, media, at)
            }
        }
    }

    private fun endChange() {
        changeTurn++
        changing = false
        changeFailed = false
        pauseNext = false
    }

    private fun show(item: CastItem, media: CastReady, from: Double) {
        val link = connection ?: return
        val mine = turn
        shownLook = item.look
        val at = from / shownLook.speed
        duration = null
        hold(at)
        phase = Phase.LOADING
        still = media.type.startsWith("image/") // también un GIF de una sola imagen
        source.changed()
        // con el número, la dirección cambia aunque se repita: así se distingue de la vez anterior
        sent = "http://${link.localAddress}:${source.port}${media.path.replaceFirst("/", "/$mine/")}"
        link.load(Media(sent, media.type, item.title.takeIf { item.kind == CastItem.VIDEO }), at)
        later(LOAD_SECONDS) { if (turn == mine && phase == Phase.LOADING) rejected() }
    }

    /**
     * Un GIF se ve entero una vez, dure lo que dure. Solo da más vueltas si es tan corto que a la tele no le da tiempo a
     * enseñarlo, o si se va a quedar en la tele, para que no se note tanto el corte al volver a mandarlo.
     */
    private fun loopsFor(item: CastItem) = if (items.size == 1 || item === items.last() && !repeat) STAYING_GIF else SHORTEST_GIF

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
        if (phase != Phase.PLAYING || still) time
        else (time + (System.nanoTime() - timeAt) / 1e9).coerceAtMost(duration ?: Double.MAX_VALUE)

    private fun shown() {
        failures = 0
        retries = 0
        shownAt = System.nanoTime()
        val index = items.indexOf(current)
        val next = items.getOrNull(index + 1) ?: items.firstOrNull().takeIf { repeat }
        // se adelanta lo siguiente, para que no haya esperas entre uno y otro
        val to = device
        if (next != null && next !== current && !next.pending && to != null) {
            source.prepare(next, to, loopsFor(next), urgent = false, convert = next.id in converted, look = next.look) {}
        }
    }

    private val events = object : TvLink.Listener {
        private fun mine(link: TvLink, task: () -> Unit) = synchronized(this@CastPlayer) { if (link === connection) task() }

        override fun onReady(link: TvLink) = mine(link) {
            ready = true
            reached = true
            applyVolume()
            poll?.cancel(false)
            poll = clock.scheduleWithFixedDelay({ link.askState() }, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS)
            val item = current?.takeIf { it in items } ?: items.firstOrNull()
            if (item == null) stop() else start(item, if (item.kind == CastItem.VIDEO) time * shownLook.speed else 0.0)
        }

        override fun onMedia(link: TvLink, url: String, state: MediaState) = mine(link) {
            if (url != sent) return@mine
            if (phase == Phase.PREPARING || phase == Phase.CONNECTING || phase == Phase.OFF) return@mine // aún habla de lo anterior
            if (state.player == "IDLE" && state.idleReason == "ERROR") return@mine rejected()
            if (still) {
                if (phase != Phase.LOADING) return@mine
                phase = if (pauseNext) Phase.PAUSED else Phase.PLAYING
                pauseNext = false
                if (changing) return@mine source.changed() // ya se está preparando otro
                if (phase == Phase.PLAYING) startTimer()
                shown()
                return@mine source.changed()
            }
            state.duration?.let { duration = it }
            // recién dado el salto, la tele puede contar aún por dónde iba: con varios seguidos se perdería alguno
            state.time?.takeUnless { System.nanoTime() - seekAt < SEEK_DELAY && abs(it - time) > 3 }?.let(::hold)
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
            if (first && phase != Phase.LOADING) {
                if (pauseNext && phase == Phase.PLAYING) {
                    pauseNext = false
                    pause()
                }
                if (!changing) shown()
            }
            source.changed()
        }

        override fun onFailed(link: TvLink, url: String) = mine(link) {
            if (url == sent && phase != Phase.PREPARING && phase != Phase.CONNECTING && phase != Phase.OFF) rejected()
        }

        override fun onDenied(link: TvLink) = mine(link) { stop(DENIED) }

        override fun onVolume(link: TvLink, level: Double) = mine(link) {
            volumeIs(level)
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
        const val SEEK_DELAY = 2_500_000_000L
        const val SHORTEST_GIF = 3
        const val STAYING_GIF = 60
        const val DEFAULT_VOLUME = 0.05
        const val LOUD = 0.1
        const val VOLUME_DELAY = 1_500_000_000L
        const val VOLUME_SETTLE = 4_000_000_000L
        /** Con el mando no se sube tanto de una vez. */
        const val VOLUME_JUMP = 0.25
        const val VOLUME_STEP = 0.035
        const val MAX_VOLUME_FIXES = 10
        const val UNREACHABLE = "No se ha podido conectar con la tele. Comprueba que está encendida y en el mismo wifi que el móvil."
        const val DENIED = "La tele no ha dado permiso al móvil. Vuelve a intentarlo y acéptalo en su pantalla. Si no pregunta, búscalo en los ajustes de la tele, en la conexión de dispositivos externos."
        const val LOST = "Se ha perdido la conexión con la tele."
        const val TAKEN = "La tele ha dejado de mostrar la lista: se ha parado desde otro sitio o la está usando otra app."
    }
}
