// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.Inet4Address
import okhttp3.Dns

/** 出口协议偏好（设置界面与诊断共用）。 */
enum class EgressMode(val label: String) {
    AUTO("自动"),
    IPV4("仅 IPv4"),
}

/**
 * 全局出口协议偏好。默认 AUTO：沿用系统解析顺序（现状行为）。
 * 部分家庭网络下发公网 IPv6 前缀但上游不通（半残 IPv6）：OkHttp 首选 AAAA
 * 地址时 TCP 握手挂起到连接超时，详情/发现页的 15 秒预算被耗尽，表现为
 * 「请求超时」，而 8 秒连接超时的榜单客户端能回退 IPv4 所以看似正常。
 * 固定 IPV4 后所有域名解析只返回 A 记录；解析不出 A 记录时抛
 * UnknownHostException，走既有临时故障重试，不回退到可能黑洞的 IPv6。
 */
object EgressPreference {
    @Volatile
    var mode: EgressMode = EgressMode.AUTO

    /** 包装任意系统解析；AUTO 原样透传，IPV4 只保留 A 记录。可注入固定解析用于测试。 */
    fun wrap(system: Dns): Dns =
        object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                val addresses = system.lookup(hostname)
                return if (mode != EgressMode.IPV4) addresses
                else addresses.filterIsInstance<Inet4Address>().ifEmpty {
                    throw java.net.UnknownHostException(hostname)
                }
            }
        }

    /**
     * 每次解析读取当前偏好；OkHttp 为每个新连接重新查询 Dns，因此切换后
     * 新建连接立即生效。已建立的空闲连接仍可能复用旧协议，由设置层清理
     * 连接池。字面 IP 地址经 Dns.SYSTEM 原样返回，不受过滤影响。
     */
    val dns: Dns = wrap(Dns.SYSTEM)
}
