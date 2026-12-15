package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_screenshot}：整页截图落盘，返回路径 */
final class CdpScreenshotTool implements Tool {

    private final CdpBrowserService cdp;

    CdpScreenshotTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_screenshot";
    }

    @Override
    public String description() {
        return "用 CDP 引擎给当前页面截图并保存到工作区，返回文件路径。"
                + "若同时提供 browser_* 工具，默认优先用 browser_screenshot。";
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
        String path = cdp.screenshotSync(Json.required(args, "pageId"));
        ObjectNode out = Json.MAPPER.createObjectNode();
        out.put("pageId", args.get("pageId").asText());
        out.put("path", path);
        return Json.MAPPER.writeValueAsString(out);
    }

}
