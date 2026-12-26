package dev.stride.reader.record

/** What the recorder is doing right now, for the record probes only. Nothing in the app depends on it. */
object RecorderDiagnostics {
    @Volatile var serviceRunning = false
        private set
    @Volatile var notificationSummary: String? = null
        private set
    // The icons that the last notification hid while blinking.
    @Volatile var notificationHidden: List<String> = emptyList()
        private set
    @Volatile var log: TrackLogWriter? = null
    @Volatile var imuLog: ImuLog? = null
    @Volatile var primaryGpsSource: String? = null
    @Volatile var secondaryGpsSource: String? = null
    @Volatile var fullTracking = false
    // What the chip says itself, since Android 14.
    @Volatile var chipFullTracking: Boolean? = null
    @Volatile var trackSource: String? = null
    @Volatile var stadium: () -> StadiumStatus? = { null }
    @Volatile var gmsAvailable: Boolean? = null

    fun service(running: Boolean, summary: String? = notificationSummary, hidden: List<String> = emptyList()) {
        serviceRunning = running
        notificationSummary = summary.takeIf { running }
        notificationHidden = hidden
    }

    fun fileClosed() {
        log = null
        imuLog = null
        primaryGpsSource = null
        secondaryGpsSource = null
        trackSource = null
        fullTracking = false
        chipFullTracking = null
        stadium = { null }
    }
}
