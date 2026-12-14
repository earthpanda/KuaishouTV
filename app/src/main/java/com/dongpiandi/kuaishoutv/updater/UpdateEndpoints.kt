package com.dongpiandi.kuaishoutv.updater

/**
 * GitHub 在国内直连经常被 TLS 干扰（超时），这里给出回退顺序：
 * 先直连，失败再依次尝试公开加速镜像（镜像只做转发，完整性仍由 SHA256 保证）。
 */
internal object UpdateEndpoints {

    // 按实测可用性排序（国内到 GitHub 的开源加速线路）
    private val mirrors = listOf(
        "https://ghfast.top/",
        "https://ghproxy.xyz/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://ghproxy.cc/",
        "https://gh.llkk.cc/",
    )

    /** 清单等小文件：直连优先（省流量、快）。 */
    fun candidates(url: String): List<String> =
        listOf(url) + mirrors.map { it + url }

    /** APK 等大文件：镜像优先（国内直连普遍被限速或直接失败）。 */
    fun downloadCandidates(url: String): List<String> =
        mirrors.map { it + url } + url
}