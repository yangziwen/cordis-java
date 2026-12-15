package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_close}：关掉页面（关掉它的 target，cookie/存储随临时 profile 在服务关闭时清理） */
final class CdpCloseTool implements Tool {

    private final CdpBrowserService cdp;

    CdpCloseTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_close";
    }

    @Override
    public String description() {
        return "用 CDP 引擎关闭一个浏览器页面。任务完成后请关掉，否则页面会一直占着内存"
                + "（服务端也有 LRU 上限，但别依赖它）。"
                + "若同时提供 browser_* 工具，默认优先用 browser_close。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"pageId\":{\"type\":\"string\",\"description\":\"cdp_open 返回的 pageId\"}},"
                + "\"required\":[\"pageId\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        String pageId = args.path("pageId").asText("");
        boolean closed = cdp.closeSync(pageId);
        ObjectNode out = Json.MAPPER.createObjectNode();
        out.put("pageId", pageId);
        out.put("closed", closed);
        return Json.MAPPER.writeValueAsString(out);
    }

}
