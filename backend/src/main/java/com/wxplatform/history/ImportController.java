package com.wxplatform.history;

import com.wxplatform.common.Inputs;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 群聊历史导入。检查、入库和撤销在后台执行，页面轮询批次状态。 */
@RestController
@RequestMapping("/api/admin/imports")
public class ImportController {

    private final ImportService imports;

    public ImportController(ImportService imports) {
        this.imports = imports;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return imports.list();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return imports.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody JsonNode body) {
        return imports.create(body);
    }

    /** 上传一段文件内容，请求体是原始字节，每段最多 8 MB。 */
    @PutMapping("/{id}/content")
    public Map<String, Object> append(@PathVariable long id, @RequestParam long offset, HttpServletRequest request)
            throws IOException {
        return imports.append(id, offset, request.getInputStream());
    }

    @PostMapping("/{id}/preview")
    public Map<String, Object> preview(@PathVariable long id) {
        imports.recheck(id);
        return imports.get(id);
    }

    /** Body: {"previewVersion":1,"manifestHash":"检查结果中的 sha256"} */
    @PostMapping("/{id}/commit")
    public Map<String, Object> commit(@PathVariable long id, @RequestBody JsonNode body) {
        imports.commit(id, Inputs.id(body.path("previewVersion"), "检查版本"),
                Inputs.text(body, "manifestHash", "文件摘要", 64));
        return imports.get(id);
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable long id) {
        imports.cancel(id);
        return imports.get(id);
    }

    @PostMapping("/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable long id) {
        imports.revoke(id);
        return imports.get(id);
    }
}
