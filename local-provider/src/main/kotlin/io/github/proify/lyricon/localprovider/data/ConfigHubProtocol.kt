package io.github.proify.lyricon.localprovider.data

/**
 * 配置中心协议：模块 App 推送配置，SystemUI 常驻保管，播放器向 SystemUI 注册并接收。
 *
 * 歌词投递与配置读取都不再要求模块 App 进程存活。
 */
internal object ConfigHubProtocol {
    const val PROVIDER_PACKAGE = "io.github.proify.lyricon.localprovider"
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    /** 模块 App -> SystemUI：推送最新配置。 */
    const val ACTION_PUSH = "io.github.proify.lyricon.localprovider.CONFIG_HUB_PUSH"

    /** 播放器 -> SystemUI：注册配置订阅者并请求当前配置。 */
    const val ACTION_REGISTER = "io.github.proify.lyricon.localprovider.CONFIG_HUB_REGISTER"

    /** SystemUI -> 播放器：配置中心已就绪（SystemUI 重启后用于让播放器重新注册）。 */
    const val ACTION_READY = "io.github.proify.lyricon.localprovider.CONFIG_HUB_READY"

    /** SystemUI -> 播放器：配置内容（Messenger 消息）。 */
    const val MSG_CONFIG = 1

    const val EXTRA_MESSENGER = "messenger"
    const val EXTRA_PACKAGE = "package"

    /** 与 StateProvider 的 config 响应保持同一组字段。 */
    const val KEY_JSON = "json"
    const val KEY_RETRY = "retry"
    const val KEY_PREVIEW_UNTIL = "previewUntil"
    const val KEY_FAVORITE_SEEDS = "favorite_seeds"
    const val KEY_PLAYERS = "players"
    const val KEY_REVISION = "revision"
    const val KEY_INSTANCE = "instance"

    const val MAX_JSON = 380_000
    const val MAX_SEEDS = 180_000
}
