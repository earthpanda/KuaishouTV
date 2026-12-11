package com.dongpiandi.kuaishoutv.network

import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

private val wwwProfileTickets = listOf("kuaishou.server.web_st", "passToken", "kuaishou.server.webday7_st")
private val accountMenuLabels = setOf("更多", "发现", "关注", "直播", "赛事", "上传作品", "添加桌面",
    "恢复旧版", "返回旧版", "设置", "登录", "立即登录", "扫码登录", "退出登录", "注册")

internal fun webProfileNickname(raw: String?): String? =
    raw?.trim()?.trimEnd('›', '»', '>', '→')?.trim()?.takeIf {
        it.length in 1..20 && it !in accountMenuLabels
    }

internal fun wwwProfileSessionKey(cookies: Map<String, String>): String? {
    val ticket = wwwProfileTickets.firstOrNull { !cookies[it].isNullOrBlank() } ?: return null
    val identity = accountProfileId(cookies["userId"])?.let { "uid:$it" } ?: "$ticket:${cookies.getValue(ticket)}"
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

internal data class WebProfileProbe(
    val profile: PublicProfile,
    val rendered: Boolean,
    val apiStatus: Int?,
    val apiPending: Boolean,
    val source: String,
)

internal class WebProfileCapture {
    var result: WebProfileProbe? = null
        private set

    fun accept(probe: WebProfileProbe?): WebProfileProbe? {
        val previous = result
        if (probe == null || !probe.rendered) return previous
        if (previous == null && !probe.profile.hasCompleteDetails) return null
        if (previous?.profile?.id != null) return previous
        result = if (previous == null) probe else previous.copy(
            profile = previous.profile.fillMissing(probe.profile),
            source = if (probe.profile.id != null) probe.source else previous.source,
            apiStatus = probe.apiStatus ?: previous.apiStatus,
        )
        return result
    }
}

internal fun readWebProfileProbe(raw: String?): WebProfileProbe? {
    val json = decodeProfileJson(raw).value as? JsonObject ?: return null
    fun field(key: String) = json[key] as? JsonPrimitive
    val name = webProfileNickname(field("nickname")?.takeIf { it.isString }?.contentOrNull)
    return WebProfileProbe(
        PublicProfile(displayProfileId(field("id")?.contentOrNull), name, profileAvatarUrl(field("avatar")?.contentOrNull, KUAISHOU_ORIGIN)),
        field("rendered")?.booleanOrNull == true,
        field("apiStatus")?.intOrNull,
        field("apiPending")?.booleanOrNull == true,
        field("source")?.contentOrNull?.takeIf { it in setOf("dom", "state", "api") } ?: "none",
    )
}

internal fun webProfileScript(accountId: String?, generation: Long): String =
    WWW_PROFILE_JS.replace("__ACCOUNT_ID__", JsonPrimitive(accountId.orEmpty()).toString())
        .replace("__SESSION_GENERATION__", generation.toString())
        .replace("__ACCOUNT_MENU__", accountMenuLabels.joinToString(",", "[", "]") { JsonPrimitive(it).toString() })

private val WWW_PROFILE_JS = """
(() => {
  if (location.origin !== 'https://www.kuaishou.com') return null;
  const accountId = __ACCOUNT_ID__;
  const menus = new Set(__ACCOUNT_MENU__);
  const visible = el => {
    const r = el.getBoundingClientRect();
    const style = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && style.display !== 'none' && style.visibility === 'visible' &&
      !el.closest('[hidden],[aria-hidden="true"],[inert]');
  };
  const string = value => typeof value === 'string' ? value.trim() : '';
  const handle = value => {
    const id = string(value);
    return /^[a-z0-9_-]{1,80}$/i.test(id) && !/^\d+$/.test(id) ? id : '';
  };
  const name = value => {
    const text = string(value).replace(/\s*[›»>→]+\s*$/, '');
    return text.length && text.length <= 20 && !menus.has(text) && !/快手\s*(?:号|ID)|ICP备|copyright/i.test(text)
      ? text : '';
  };
  const image = value => {
    try {
      const raw = string(typeof value === 'object' && value !== null ? value.url : value);
      if (!raw) return '';
      const bareHost = /^(?:[a-z0-9-]+\.)+(?!(?:png|jpe?g|webp|gif|avif|svg|ico|bmp)(?:[/?#]|$))[a-z]{2,}(?::[0-9]+)?(?:[/?#]|$)/i;
      const url = new URL(bareHost.test(raw) ? 'https://' + raw : raw, location.origin);
      return url.protocol === 'https:' && !url.username && !url.password ? url.href : '';
    } catch (_) { return ''; }
  };
  const labelledId = text => handle((text.match(/快手\s*(?:ID|号)\s*[：:]?\s*([a-z0-9_-]+)/i) || [])[1]);
  const linkId = link => {
    try {
      const url = new URL(link.href);
      return url.origin === location.origin ? handle((url.pathname.match(/^\/profile\/([^/]+)\/?$/) || [])[1]) : '';
    } catch (_) { return ''; }
  };
  const dataId = el => handle(el.getAttribute('data-kwai-id')) || handle(el.getAttribute('data-kuaishou-id'));
  const avatarSelector = 'img[class*="avatar" i], [class*="avatar" i] img, img[src*="head" i]';
  const nameSelector = '[class*="username" i],[class*="nickname" i],[class*="user-name" i]';
  const accountSelector = '[class*="sidebar" i],[class*="side-bar" i],[class*="login-user" i],' +
    '[class*="user-panel" i],[class*="user-info" i],[class*="userinfo" i],[class*="user-card" i],aside,nav';
  const sideFooter = rect => rect.left >= 0 && rect.right <= Math.min(340, innerWidth * .45) &&
    rect.top >= innerHeight * .62 && rect.top < innerHeight;
  const accountLinks = [...document.querySelectorAll('a[href*="/profile/"]')]
    .filter(el => linkId(el) && visible(el) && sideFooter(el.getBoundingClientRect()));
  let dom = null;
  let best = -1;
  for (const img of document.images) {
    if (!visible(img)) continue;
    const rawSrc = img.getAttribute('src') || '';
    const src = image(img.getAttribute('srcset') ? img.currentSrc || rawSrc : rawSrc || img.currentSrc);
    if (!src) continue;
    const rect = img.getBoundingClientRect();
    const inSideFooter = sideFooter(rect);
    const marked = img.matches(avatarSelector);
    const inTopAccountArea = rect.left >= innerWidth * .60 && rect.top >= 0 && rect.bottom <= Math.min(170, innerHeight * .30);
    if (!inSideFooter && !inTopAccountArea) continue;
    if (!inSideFooter && !marked) continue;
    let row = img.parentElement;
    let nearestName = '';
    let nearestId = '';
    for (let depth = 0; row && depth < 5; depth++, row = row.parentElement) {
      const box = row.getBoundingClientRect();
      if (box.width > 420 || box.height > 230) break;
      if (!inSideFooter && !row.closest(accountSelector)) continue;
      const link = img.closest('a[href*="/profile/"]') || row.closest('a[href*="/profile/"]') ||
        [...row.querySelectorAll('a[href*="/profile/"]')].find(el => visible(el) && linkId(el));
      const named = [...row.querySelectorAll(nameSelector)].filter(visible).map(el => name(el.innerText)).find(Boolean);
      const walker = document.createTreeWalker(row, NodeFilter.SHOW_TEXT);
      let sibling = '';
      while (!sibling && walker.nextNode()) {
        const node = walker.currentNode;
        const parent = node.parentElement;
        if (parent && visible(parent) && !parent.closest('script,style,button,[role="menuitem"]')) {
          sibling = name(node.nodeValue);
        }
      }
      const id = nearestId || (link ? linkId(link) : '') || labelledId(row.innerText || '') || dataId(row);
      const nickname = nearestName || named || sibling || (link && name(link.textContent)) || '';
      if (nickname || id) {
        nearestName = nickname;
        nearestId = id;
        const score = (inSideFooter ? 40 : 0) + (marked ? 5 : 0) + (nickname ? 20 : 0) + (id ? 6 : 0) - depth;
        if (score > best) {
          best = score;
          dom = {nickname, avatar: src, id, row, inSideFooter};
        }
        if (nickname && id) break;
      }
    }
  }
  if (!dom) return {rendered: false};
  if (!dom.id) {
    // The account link can sit beside the avatar button instead of wrapping it.
    const region = dom.row.closest(accountSelector);
    if (region) {
      const links = [...region.querySelectorAll('a[href*="/profile/"]')]
        .filter(el => visible(el) && linkId(el) && (!dom.nickname || name(el.textContent) === dom.nickname));
      if (links.length === 1) {
        dom.id = linkId(links[0]);
        if (!dom.nickname) dom.nickname = name(links[0].textContent);
      }
    }
    if (!dom.id && dom.inSideFooter) {
      const matching = accountLinks.filter(el => name(el.textContent) === dom.nickname);
      const ids = [...new Set((matching.length ? matching : accountLinks).map(linkId))];
      if (ids.length === 1) dom.id = ids[0];
    }
  }
  delete dom.row;
  delete dom.inSideFooter;

  // Restrict state lookup to account-shaped objects and require a match against the rendered account.
  const details = obj => {
    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return null;
    return {
      id: handle(obj.kwaiId) || handle(obj.kuaishouId) || handle(obj.userKwaiId) || handle(obj.id) ||
        handle(obj.user_id) || handle(obj.userId) || handle(obj.originUserId),
      nickname: name(obj.nickname || obj.nickName || obj.userName || obj.user_name || obj.name),
      avatar: image(obj.avatar || obj.headurl || obj.headUrl || obj.headerUrl || obj.avatarUrl || obj.portrait),
      ids: [obj.id, obj.userId, obj.user_id, obj.originUserId, obj.kwaiId, obj.kuaishouId, obj.userKwaiId]
        .filter(v => v != null).map(String)
    };
  };
  const find = (root, fromApi) => {
    const nodes = [[root, fromApi, 0]];
    const seen = new WeakSet();
    for (let i = 0; i < nodes.length && i < 600; i++) {
      const [obj, eligible, depth] = nodes[i];
      if (!obj || typeof obj !== 'object' || Array.isArray(obj) || seen.has(obj)) continue;
      seen.add(obj);
      if (eligible) {
        const data = details(obj);
        const sameAccount = (accountId && data.ids.includes(accountId)) || (dom.id && data.ids.includes(dom.id)) ||
          (data.nickname === dom.nickname && (fromApi || data.avatar === dom.avatar));
        if (sameAccount && data.id) return data;
      }
      if (depth === 6) continue;
      for (const [key, value] of Object.entries(obj)) {
        if (value && typeof value === 'object' && !Array.isArray(value)) {
          nodes.push([value, /^(ownerInfo|userInfo|profile|userProfile|loginUser|currentUser|self|user|account|data)$/i.test(key), depth + 1]);
        }
      }
    }
    return null;
  };
  const state = find(window.__INITIAL_STATE__, false) || find(window.__NUXT__, false);
  const id = dom.id || state?.id;
  if (id) return {...dom, nickname: dom.nickname || state?.nickname || '', id, rendered: true, source: dom.id ? 'dom' : 'state'};

  // evaluateJavascript cannot await a Promise. Store only the sanitized result for the next read.
  let api = window.__ksTvAccountInfo;
  if (!api || api.generation !== __SESSION_GENERATION__) {
    api = window.__ksTvAccountInfo = {generation: __SESSION_GENERATION__, pending: true};
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 2600);
    fetch('/rest/wd/user/profile', {credentials: 'include', signal: controller.signal})
      .then(async reply => {
        api.status = reply.status;
        if (reply.ok) api.profile = find(await reply.json(), true);
      }).catch(() => {}).finally(() => { clearTimeout(timeout); api.pending = false; });
  }
  return {...dom, nickname: dom.nickname || api.profile?.nickname || '', id: api.profile?.id || '',
    rendered: true, source: api.profile ? 'api' : 'dom',
    apiStatus: api.status, apiPending: api.pending};
})()
""".trimIndent()
