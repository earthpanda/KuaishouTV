package com.dongpiandi.kuaishoutv.updater

/**
 * GitHub 在国内直连经常被 TLS 干扰（超时），这里给出回退顺序：
 * 先直连，失败再依次尝试公开加速镜像（镜像只做转发，完整性仍由 SHA256 保证）。
 */
internal object UpdateEndpoints {

    private val mirrors = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
    )

    /** 返回同一个 GitHub 地址的多个可用前缀（直连在前）。 */
    fun candidates(url: String): List<String> =
        listOf(url) + mirrors.map { it + url }
}