package io.github.gcbond.openhc.platform.usb

/**
 * 有线会话结束的原因。
 *
 * 这是跨层共享的数据模型：应用层的 [io.github.gcbond.openhc.connection.EndCause.Wired]
 * 和状态文案都引用它，所以从有线能力层里独立出来单独保留。
 */
enum class WiredEndReason {
    /** 调用方主动结束了会话。 */
    STOPPED,

    /** 已经有一个有线会话在进行。 */
    BUSY,

    /** 车机不支持 USB 主机模式。 */
    USB_HOST_UNSUPPORTED,

    /** 还没拿到 VPN 授权。 */
    VPN_CONSENT_REQUIRED,

    /** 系统不让用 VPN（设备策略禁止等）。 */
    VPN_UNAVAILABLE,

    /** 建 TUN 失败。 */
    VPN_FAILED,

    /** 等手机插上超时（只有设置了等待上限时才会出现）。 */
    PHONE_NOT_FOUND,

    /** 用户拒绝了 USB 授权。 */
    USB_PERMISSION_DENIED,

    /** 等 USB 授权超时。 */
    USB_PERMISSION_TIMEOUT,

    /** carInfo 控制传输失败。 */
    CAR_INFO_FAILED,

    /** 发了 carInfo，手机迟迟没有切成 USB 网卡。 */
    PHONE_DID_NOT_SWITCH,

    /** 手机切成 USB 网卡后接口不对，或抢占、切换失败。 */
    USB_NETWORK_UNUSABLE,

    /** 手机被拔掉，或者手机自己结束了连接。 */
    PHONE_UNPLUGGED,

    /** USB 收发持续出错。 */
    LINK_LOST,

    /** VPN 授权被撤销（用户断开，或被别的 VPN 应用顶替）。 */
    VPN_REVOKED,

    /** TUN 被系统关掉。 */
    TUNNEL_CLOSED,

    /** 意外错误（程序缺陷）。 */
    ERROR,
}
