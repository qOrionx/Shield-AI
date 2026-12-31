package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode

/**
 * Detects Russian mobile "Whitelist" mode (БС) using a probe matrix with hysteresis:
 * - RU whitelisted sites reachable DIRECT  AND  normal global endpoints unreachable DIRECT -> WHITELIST
 * - Global endpoints reachable DIRECT -> NORMAL
 * - Neither reachable -> offline (keep previous mode to avoid flapping)
 */
class WhitelistDetector(
    private val enterThreshold: Int = 2,
    private val exitThreshold: Int = 2
) {
    data class MatrixSample(
        val ruOkCount: Int,
        val ruTotal: Int,
        val globalOkCount: Int,
        val globalTotal: Int
    )

    data class DetectionResult(
        val mode: NetworkMode,
        val changed: Boolean,
        val reason: String
    )

    private var currentDetectedMode: NetworkMode = NetworkMode.NORMAL
    private var wlStreak: Int = 0
    private var normalStreak: Int = 0

    fun currentMode(override: ModeOverride): NetworkMode {
        return when (override) {
            ModeOverride.AUTO -> currentDetectedMode
            ModeOverride.FORCE_NORMAL -> NetworkMode.NORMAL
            ModeOverride.FORCE_WHITELIST -> NetworkMode.WHITELIST
        }
    }

    fun evaluate(
        sample: MatrixSample,
        override: ModeOverride = ModeOverride.AUTO,
        immediate: Boolean = false
    ): DetectionResult {
        if (override != ModeOverride.AUTO) {
            val forced = if (override == ModeOverride.FORCE_WHITELIST) NetworkMode.WHITELIST else NetworkMode.NORMAL
            return DetectionResult(forced, changed = false, reason = "ручной режим: $override")
        }

        val ruAlive = sample.ruTotal > 0 && sample.ruOkCount >= 1
        val globalAlive = sample.globalTotal > 0 && sample.globalOkCount >= 1
        val effEnter = if (immediate) 1 else enterThreshold
        val effExit = if (immediate) 1 else exitThreshold

        return when {
            ruAlive && !globalAlive -> {
                wlStreak++
                normalStreak = 0
                if (currentDetectedMode == NetworkMode.WHITELIST) {
                    DetectionResult(
                        NetworkMode.WHITELIST,
                        changed = false,
                        reason = "Белые списки включены (Россия ${sample.ruOkCount}/${sample.ruTotal}, мир ${sample.globalOkCount}/${sample.globalTotal})"
                    )
                } else if (wlStreak >= effEnter) {
                    currentDetectedMode = NetworkMode.WHITELIST
                    DetectionResult(
                        NetworkMode.WHITELIST,
                        changed = true,
                        reason = "российские сайты отвечают (${sample.ruOkCount}/${sample.ruTotal}), мировые нет (0/${sample.globalTotal})"
                    )
                } else {
                    DetectionResult(
                        currentDetectedMode,
                        changed = false,
                        reason = "подтверждение белых списков ($wlStreak/$effEnter)"
                    )
                }
            }

            globalAlive -> {
                normalStreak++
                wlStreak = 0
                if (currentDetectedMode == NetworkMode.NORMAL) {
                    DetectionResult(
                        NetworkMode.NORMAL,
                        changed = false,
                        reason = "обычная сеть (мир ${sample.globalOkCount}/${sample.globalTotal}, Россия ${sample.ruOkCount}/${sample.ruTotal})"
                    )
                } else if (normalStreak >= effExit) {
                    currentDetectedMode = NetworkMode.NORMAL
                    DetectionResult(
                        NetworkMode.NORMAL,
                        changed = true,
                        reason = "обычный интернет вернулся (${sample.globalOkCount}/${sample.globalTotal})"
                    )
                } else {
                    DetectionResult(
                        currentDetectedMode,
                        changed = false,
                        reason = "проверка выхода из белых списков ($normalStreak/$effExit)"
                    )
                }
            }

            else -> {
                // Both RU and global failed -> likely no signal / airplane mode. Do not flap.
                DetectionResult(
                    currentDetectedMode,
                    changed = false,
                    reason = "нет сети (RU 0/${sample.ruTotal}, global 0/${sample.globalTotal})"
                )
            }
        }
    }

    /** Instant transition helper when network switches (e.g., cellular -> Wi-Fi) and probe confirms immediately. */
    fun resetOnNetworkChange(initialMode: NetworkMode = NetworkMode.NORMAL) {
        wlStreak = 0
        normalStreak = 0
        currentDetectedMode = initialMode
    }

    fun forceDetectedForTest(mode: NetworkMode) {
        currentDetectedMode = mode
        wlStreak = 0
        normalStreak = 0
    }
}
