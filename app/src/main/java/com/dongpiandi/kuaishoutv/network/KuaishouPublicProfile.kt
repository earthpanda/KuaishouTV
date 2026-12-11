package com.dongpiandi.kuaishoutv.network

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class PublicProfile(
    val id: String? = null,
    val nickname: String? = null,
    val avatarUrl: String? = null,
) {
    val hasDetails get() = nickname != null || avatarUrl != null
    val hasCompleteDetails get() = nickname != null && avatarUrl != null

    fun fillMissing(other: PublicProfile) = PublicProfile(
        id ?: other.id, nickname ?: other.nickname, avatarUrl ?: other.avatarUrl,
    )
}

private val profileIdPattern = Regex("[A-Za-z0-9_-]{1,80}")
private val profileIdKeys = listOf("id", "originUserId", "userId", "user_id", "principalId", "kwaiId", "kuaishouId", "userKwaiId")

internal fun accountProfileId(raw: String?): String? =
    raw?.trim()?.takeIf { it != "0" && profileIdPattern.matches(it) }

internal fun displayProfileId(raw: String?): String? =
    accountProfileId(raw)?.takeUnless { it.all { digit -> digit in '0'..'9' } }

internal fun profileIds(owner: JsonObject): Set<String> =
    profileIdKeys.mapNotNull { accountProfileId(owner.text(it)) }.toSet()

internal fun profileIdFrom(owner: JsonObject): String? =
    profileIds(owner).let { ids -> ids.firstOrNull { displayProfileId(it) != null } ?: ids.firstOrNull() }

internal fun publicProfileUrl(origin: String, accountId: String): HttpUrl =
    origin.toHttpUrl().newBuilder().addPathSegment("profile").addPathSegment(accountId).build()

private val bareAvatarHost = Regex(
    """^(?:[a-z0-9-]+\.)+(?!(?:png|jpe?g|webp|gif|avif|svg|ico|bmp)(?:[/?#]|$))[a-z]{2,}(?::[0-9]+)?(?:[/?#]|$)""",
    RegexOption.IGNORE_CASE,
)

internal fun profileAvatarUrl(raw: String?, origin: String? = null): String? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val absolute = when {
        value.startsWith("//") -> "https:$value".toHttpUrlOrNull()
        bareAvatarHost.containsMatchIn(value) -> "https://$value".toHttpUrlOrNull()
        else -> value.toHttpUrlOrNull() ?: origin?.toHttpUrlOrNull()?.resolve(value)
    }
    return absolute?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty()
    }?.toString()
}

internal fun readPublicProfilePage(html: String, accountIds: Set<String>): PublicProfile {
    val state = parseInitialState(html)
    val matches = publicProfileObjects(state).filter { owner ->
        profileIds(owner).any(accountIds::contains)
    }
    return matches.fold(PublicProfile()) { profile, owner ->
        var details = readPublicProfile(owner)
        for (key in listOf("profile", "ownerInfo", "userInfo")) {
            val child = owner[key] as? JsonObject ?: continue
            if (profileIds(child).isEmpty()) details = details.fillMissing(readPublicProfile(child))
        }
        profile.fillMissing(details)
    }
}

internal fun readPublicListing(root: JsonObject?, accountIds: Set<String>): PublicProfile {
    val data = root?.get("data") as? JsonObject ?: return PublicProfile()
    val author = data.objects("list").asSequence()
        .flatMap { it.objects("gameLiveInfo").asSequence() }
        .flatMap { it.objects("liveInfo").asSequence() }
        .mapNotNull { it["author"] as? JsonObject }
        .firstOrNull { owner -> profileIds(owner).any(accountIds::contains) }
    return author?.let(::readPublicProfile) ?: PublicProfile()
}

private fun JsonObject.objects(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

internal fun readPublicProfile(owner: JsonObject): PublicProfile {
    val avatar = sequenceOf("avatar", "headurl", "headUrl", "headerUrl", "portrait").mapNotNull { key ->
        profileAvatarUrl(owner.text(key) ?: (owner[key] as? JsonObject)?.text("url"))
    }.firstOrNull()
    val name = sequenceOf("name", "userName", "user_name", "nickname").mapNotNull(owner::text).firstOrNull()
    return PublicProfile(displayProfileId(profileIdFrom(owner)), name, avatar)
}

private fun publicProfileObjects(root: JsonObject): Sequence<JsonObject> = sequence {
    // Profile state may be nested in stores. Skip arrays such as feed and recommendation lists.
    val stack = ArrayDeque<JsonObject>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        val node = stack.removeFirst()
        for ((key, child) in node) {
            if (child !is JsonObject) continue
            if (key in setOf("ownerInfo", "userInfo", "profile", "userProfile")) yield(child)
            stack.addLast(child)
        }
    }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
