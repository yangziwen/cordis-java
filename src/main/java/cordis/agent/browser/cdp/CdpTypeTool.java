package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_type}：往输入框填字，可选回车提交，返回操作后的新快照 */
final class CdpTypeTool implements Tool {

    private final CdpBrowserService cdp;

    CdpTypeTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_type";
    }

    @Override
    public String description() {
        return "用 CDP 引擎往输入框/文本域里填入文本（先清空原有内容），submit=true 时按回车提交，"
                + "返回操作后的新快照。若同时提供 browser_* 工具，默认优先用 browser_type。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"pageId\":{\"type\":\"string\",\"description\":\"cdp_open 返回的 pageId\"},"
                + "\"ref\":{\"type\":\"string\",\"description\":\"输入框在快照里的 ref\"},"
                + "\"text\":{\"type\":\"string\",\"description\":\"要填入的文本\"},"
                + "\"submit\":{\"type\":\"boolean\",\"description\":\"填完是否按回车提交，默认 false\"}},"
                + "\"required\":[\"pageId\",\"ref\",\"text\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        return Json.MAPPER.writeValueAsString(SnapshotJson.encode(cdp.typeSync(
                Json.required(args, "pageId"),
                Json.required(args, "ref"),
                args.path("text").asText(""),
                args.path("submit").asBoolean(false))));
    }

}
