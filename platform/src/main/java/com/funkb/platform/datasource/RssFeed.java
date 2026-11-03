package com.funkb.platform.datasource;

import com.funkb.platform.web.ApiException;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

final class RssFeed {

    private static final int MAX_BYTES = 1_500_000;
    private static final int MAX_ITEMS = 30;

    private RssFeed() {
    }

    static List<Item> read(String rawUrls, String authHeaders) {
        List<String> urls = urls(rawUrls);
        if (urls.isEmpty()) {
            throw ApiException.badRequest("请填写订阅地址");
        }
        if (urls.size() > 5) {
            throw ApiException.badRequest("一次最多同步 5 个订阅地址");
        }
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .build();
        List<Item> items = new ArrayList<>();
        for (String url : urls) {
            items.addAll(readOne(client, url, authHeaders));
            if (items.size() >= MAX_ITEMS) {
                return items.subList(0, MAX_ITEMS);
            }
        }
        if (items.isEmpty()) {
            throw ApiException.badRequest("订阅里没有文章");
        }
        return items;
    }

    private static List<Item> readOne(java.net.http.HttpClient client, String url, String authHeaders) {
        URI uri = parse(url);
        java.net.http.HttpRequest.Builder request = java.net.http.HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml")
                .GET();
        headers(authHeaders).forEach(request::header);
        byte[] body;
        try {
            java.net.http.HttpResponse<byte[]> response = client.send(
                    request.build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw ApiException.badRequest("订阅地址返回 " + response.statusCode());
            }
            body = response.body() == null ? new byte[0] : response.body();
        } catch (ApiException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ApiException.unavailable("读取订阅被中断");
        } catch (Exception ex) {
            throw ApiException.badRequest("无法读取订阅地址");
        }
        if (body.length == 0 || body.length > MAX_BYTES) {
            throw ApiException.badRequest("订阅内容为空或过大");
        }
        return parse(body);
    }

    private static List<Item> parse(byte[] body) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Element root = factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(body))
                    .getDocumentElement();
            List<Element> nodes = elements(root, "item");
            if (nodes.isEmpty()) {
                nodes = elements(root, "entry");
            }
            List<Item> items = new ArrayList<>();
            for (Element node : nodes) {
                if (items.size() >= MAX_ITEMS) {
                    break;
                }
                String title = text(node, "title");
                String link = link(node);
                String id = firstNonBlank(text(node, "guid"), text(node, "id"), link);
                String content = firstNonBlank(text(node, "encoded"), text(node, "content"), text(node, "description"), text(node, "summary"));
                if (title.isBlank() || id.isBlank()) {
                    continue;
                }
                items.add(new Item(id, title, link, strip(content)));
            }
            return items;
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw ApiException.badRequest("订阅内容不是有效的 RSS 或 Atom");
        }
    }

    private static URI parse(String raw) {
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("订阅地址无效");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw ApiException.badRequest("订阅地址只支持 http 或 https");
        }
        if (uri.getUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw ApiException.badRequest("订阅地址无效");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (isBlockedHost(host)) {
            throw ApiException.badRequest("订阅地址不允许访问内网或元数据主机");
        }
        return uri;
    }

    private static boolean isBlockedHost(String host) {
        if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")) {
            return false;
        }
        if (host.equals("169.254.169.254") || host.equals("metadata.google.internal") || host.endsWith(".metadata.google.internal")) {
            return true;
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            throw ApiException.badRequest("无法解析订阅地址");
        }
    }

    private static List<String> urls(String raw) {
        List<String> urls = new ArrayList<>();
        if (raw == null) {
            return urls;
        }
        for (String part : raw.split("[\\s,]+")) {
            if (!part.isBlank()) {
                urls.add(part.trim());
            }
        }
        return urls;
    }

    private static Map<String, String> headers(String raw) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return headers;
        }
        for (String line : raw.split("\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (name.matches("[A-Za-z0-9-]{1,40}") && !name.equalsIgnoreCase("host") && !value.isBlank()) {
                headers.put(name, value);
            }
        }
        return headers;
    }

    private static List<Element> elements(Element root, String name) {
        List<Element> found = new ArrayList<>();
        NodeList nodes = root.getElementsByTagNameNS("*", name);
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element) {
                found.add(element);
            }
        }
        return found;
    }

    private static String text(Element parent, String name) {
        for (Element element : elements(parent, name)) {
            if (element.getParentNode() == parent) {
                return element.getTextContent() == null ? "" : element.getTextContent().trim();
            }
        }
        return "";
    }

    private static String link(Element parent) {
        String plain = text(parent, "link");
        if (!plain.isBlank()) {
            return plain;
        }
        for (Element element : elements(parent, "link")) {
            if (element.getParentNode() != parent) {
                continue;
            }
            String href = element.getAttribute("href");
            if (!href.isBlank()) {
                return href.trim();
            }
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String strip(String html) {
        String text = html == null ? "" : html.replaceAll("<[^>]+>", " ");
        text = text.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"");
        return text.replaceAll("\\s+", " ").trim();
    }

    record Item(String id, String title, String link, String content) {

        String markdown() {
            StringBuilder body = new StringBuilder("# ").append(title).append("\n\n");
            if (!link.isBlank()) {
                body.append("来源：").append(link).append("\n\n");
            }
            body.append(content.isBlank() ? title : content).append("\n");
            return body.toString();
        }

        byte[] bytes() {
            return markdown().getBytes(StandardCharsets.UTF_8);
        }
    }
}
