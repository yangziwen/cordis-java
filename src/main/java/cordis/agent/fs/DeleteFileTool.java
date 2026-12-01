package cordis.agent.fs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.agent.Tool;
import cordis.fs.FileSystemService;
import cordis.fs.WriteResult;

/**
 * {@code delete_file}：删除一个文件，或一个空目录。
 *
 * <p>与 write / edit 一样不自己设防：沙箱、审批关口（{@code action = delete}）
 * 都在 {@link FileSystemService} 里；没开 {@code --allow-write} 时这一步会被
 * 拒绝，模型看到的是 {@code {"error":...}} 里的拒绝原因。
 *
 * <p><b>不做递归</b>：目录里还有东西就失败。这条限制写在工具描述里而不是
 * 藏在实现里——模型据此知道「先删里面的文件」，而不是反复重试同一个参数。
 */
final class DeleteFileTool implements Tool {

    private final FileSystemService fs;

    DeleteFileTool(FileSystemService fs) {
        this.fs = fs;
    }

    @Override
    public String name() {
        return "delete_file";
    }

    @Override
    public String description() {
        return "删除工作区里的一个文件（或一个已经空了的目录）。不做递归：目录里还有东西"
                + "就报错，需要先删掉里面的文件。删除前要审批，删掉之后无法恢复——"
                + "不确定内容还要不要，先 read_file 看一眼。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"path\":{\"type\":\"string\",\"description\":\"要删除的路径，相对工作区根"
                + "（如 notes.md、素材/废弃.md）；不确定有哪些文件就先 list_dir\"}},"
                + "\"required\":[\"path\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = JsonCodec.MAPPER.readTree(arguments);
        String path = args.path("path").asText("");
        WriteResult result = fs.deleteSync(path);

        ObjectNode out = JsonCodec.MAPPER.createObjectNode();
        out.put("action", result.action);
        out.put("path", result.path);
        out.put("name", nameOf(result.path));
        out.put("bytes", result.bytes);
        return JsonCodec.MAPPER.writeValueAsString(out);
    }

    /** 只回显文件名：绝对路径对模型没用，还白占上下文 */
    private static String nameOf(String absolutePath) {
        int cut = absolutePath.lastIndexOf('/');
        return cut < 0 ? absolutePath : absolutePath.substring(cut + 1);
    }

}
