package io.github.mrsantazos.mp4agif

/** Lo que cuenta la tele de lo que está enseñando. player: PLAYING, PAUSED, BUFFERING o IDLE. */
data class MediaState(val player: String, val idleReason: String?, val time: Double?, val duration: Double?)

/** Lo que se manda a la tele. */
data class Media(val url: String, val type: String, val title: String?)

/** La conexión con una tele: [CastConnection] o [DlnaConnection]. Los avisos de [Listener] llegan desde otro hilo. */
interface TvLink {
    interface Listener {
        /** Ya se puede usar [load]. */
        fun onReady(link: TvLink)
        /** Novedades de algo que se ha mandado con [load]. url: cuál, porque puede llegar cuando ya se ha mandado otra cosa. */
        fun onMedia(link: TvLink, url: String, state: MediaState)
        /** La tele no puede con eso. */
        fun onFailed(link: TvLink, url: String)
        /** La tele no se fía del móvil, y nadie lo ha aceptado en su pantalla. */
        fun onDenied(link: TvLink)
        /** level: de 0 a 1. */
        fun onVolume(link: TvLink, level: Double)
        /** taken: la tele se ha puesto con otra cosa, o alguien la ha parado. Si no, se ha perdido la conexión. */
        fun onClosed(link: TvLink, taken: Boolean)
    }

    /** La dirección del móvil en la red de la tele. */
    val localAddress: String

    /** Bloquea hasta conectar. Lanza una excepción si no se puede. */
    fun open()
    fun load(media: Media, at: Double)
    fun play()
    fun pause()
    fun seek(time: Double)
    fun askState()
    fun volume(level: Double)

    /** Para lo que se esté viendo y cierra la conexión. No avisa con [Listener.onClosed]. */
    fun stop()
}
