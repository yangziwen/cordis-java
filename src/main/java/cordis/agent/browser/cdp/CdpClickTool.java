package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_click}：按快照里的 ref 点击（真实鼠标事件），返回点击后的新快照 */
final class CdpClickTool implements Tool {

    private final CdpBrowserService cdp;

    CdpClickTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_click";
    }

    @Override
    public String description() {
        return "用 CDP 引擎点击页面上某个元素（ref 来自快照里的 [ref=eN]，须是最近一次快照的编号），"
                + "返回点击后的新快照。若同时提供 browser_* 工具，默认优先用 browser_click。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"pageId\":{\"type\":\"string\",\"description\":\"cdp_open 返回的 pageId\"},"
                + "\"ref\":{\"type\":\"string\",\"description\":\"快照里的 ref，如 e12\"}},"
                + "\"required\":[\"pageId\",\"ref\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        return Json.MAPPER.writeValueAsString(SnapshotJson.encode(
                cdp.clickSync(Json.required(args, "pageId"), Json.required(args, "ref"))));
    }

}
