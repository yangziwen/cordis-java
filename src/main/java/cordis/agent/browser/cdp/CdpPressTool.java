package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_press}：发送按键（Enter / Tab / Escape / ArrowDown / PageDown） */
final class CdpPressTool implements Tool {

    private final CdpBrowserService cdp;

    CdpPressTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_press";
    }

    @Override
    public String description() {
        return "用 CDP 引擎在当前焦点上按一个键（Enter、Tab、Escape、ArrowDown、PageDown 等），"
                + "返回操作后的新快照。若同时提供 browser_* 工具，默认优先用 browser_press。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"pageId\":{\"type\":\"string\",\"description\":\"cdp_open 返回的 pageId\"},"
                + "\"key\":{\"type\":\"string\",\"description\":\"键名，默认 Enter\"}},"
                + "\"required\":[\"pageId\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        String key = args.path("key").asText("Enter");
        return Json.MAPPER.writeValueAsString(SnapshotJson.encode(
                cdp.pressSync(Json.required(args, "pageId"), key)));
    }

}
