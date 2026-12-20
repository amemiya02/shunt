package app.shunt.feature.settings

/** Phone makers whose battery managers are known to kill background downloads unless told otherwise. */
internal enum class Vendor(val dontKillMyAppSlug: String?) {
    XIAOMI("xiaomi"),
    OPPO("oppo"),
    VIVO("vivo"),
    HUAWEI("huawei"),
    SAMSUNG("samsung"),
    OTHER(null);

    companion object {
        /** Maps `Build.MANUFACTURER` (and sub-brands) to the vendor whose settings UI the phone uses. */
        fun of(manufacturer: String): Vendor = when (manufacturer.trim().lowercase()) {
            "xiaomi", "redmi", "poco", "blackshark" -> XIAOMI
            "oppo", "realme", "oneplus" -> OPPO
            "vivo", "iqoo" -> VIVO
            "huawei", "honor" -> HUAWEI
            "samsung" -> SAMSUNG
            else -> OTHER
        }
    }
}

internal const val DONT_KILL_MY_APP_URL = "https://dontkillmyapp.com/"

internal fun Vendor.guideUrl(): String = DONT_KILL_MY_APP_URL + dontKillMyAppSlug.orEmpty()
