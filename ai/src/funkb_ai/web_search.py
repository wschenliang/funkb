"""网页搜索。目前只接不需要密钥的 DuckDuckGo HTML 结果页。"""

import re
import urllib.parse
import urllib.request
from html import unescape

USER_AGENT = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
)
LINK_RE = re.compile(
    r'class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>',
    re.IGNORECASE | re.DOTALL,
)
SNIPPET_RE = re.compile(
    r'class="result__snippet"[^>]*>(.*?)</(?:a|td|span)>',
    re.IGNORECASE | re.DOTALL,
)
TAG_RE = re.compile(r"<[^>]+>")


def search(provider: str, query: str, parameters: dict | None = None, limit: int = 5) -> list[dict]:
    del parameters
    name = (provider or "duckduckgo").strip().lower()
    if name != "duckduckgo":
        raise ValueError(f"暂不支持搜索引擎 {provider}")
    text = (query or "").strip()
    if not text:
        return []
    return _duckduckgo(text, max(1, min(limit, 8)))


def _duckduckgo(query: str, limit: int) -> list[dict]:
    url = "https://html.duckduckgo.com/html/?" + urllib.parse.urlencode({"q": query})
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept-Language": "zh-CN,zh;q=0.9"})
    with urllib.request.urlopen(request, timeout=12) as response:
        html = response.read().decode("utf-8", "replace")
    links = LINK_RE.findall(html)
    snippets = SNIPPET_RE.findall(html)
    hits = []
    for index, (href, title_html) in enumerate(links):
        if len(hits) >= limit:
            break
        target = _unwrap(unescape(href))
        if not target.startswith("http"):
            continue
        title = _text(title_html)
        snippet = _text(snippets[index]) if index < len(snippets) else ""
        if not title:
            continue
        hits.append(
            {
                "title": title,
                "url": target,
                "snippet": snippet,
                "source": urllib.parse.urlparse(target).netloc,
            }
        )
    return hits


def _unwrap(href: str) -> str:
    if href.startswith("//"):
        href = "https:" + href
    parsed = urllib.parse.urlparse(href)
    uddg = urllib.parse.parse_qs(parsed.query).get("uddg")
    if uddg:
        return uddg[0]
    return href


def _text(raw: str) -> str:
    return TAG_RE.sub("", unescape(raw or "")).replace("\n", " ").strip()
