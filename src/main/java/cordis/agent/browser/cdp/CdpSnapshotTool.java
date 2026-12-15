package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_snapshot}：重新读一次当前页面的快照（内容变了但没做操作时用） */
final class CdpSnapshotTool implements Tool {

    private final CdpBrowserService cdp;

    CdpSnapshotTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_snapshot";
    }

    @Override
    public String description() {
        return "用 CDP 引擎重新获取某个页面当前的无障碍树快照（页面自己刷新了、"
                + "或者最后一次操作没返回快照时用）。若同时提供 browser_* 工具，默认优先用 browser_snapshot。";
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
        return Json.MAPPER.writeValueAsString(
                SnapshotJson.encode(cdp.snapshotSync(Json.required(args, "pageId"))));
    }

}
