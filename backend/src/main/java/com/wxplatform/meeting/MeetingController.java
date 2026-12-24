package com.wxplatform.meeting;

import com.wxplatform.ai.BackgroundTasks;
import com.wxplatform.common.Actor;
import com.wxplatform.common.Db;
import com.wxplatform.common.Inputs;
import com.wxplatform.knowledge.TextFiles;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
public class MeetingController {

    private final MeetingService meetings;
    private final TaskService tasks;
    private final BackgroundTasks background;
    private final Db db;

    public MeetingController(MeetingService meetings, TaskService tasks, BackgroundTasks background, Db db) {
        this.meetings = meetings;
        this.tasks = tasks;
        this.background = background;
        this.db = db;
    }

    @GetMapping("/api/admin/meetings")
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> meetingList = meetings.list();
        meetingList.forEach(meeting -> meeting.put("task", background.state("meeting:" + meeting.get("id"))));
        return meetingList;
    }

    @GetMapping("/api/admin/meetings/{id}")
    public Map<String, Object> view(@PathVariable long id) {
        return meetings.view(id);
    }

    /** preview 为 true 时只返回识别结果，不保存。info 为 JSON：{"title","projectId","heldAt"}。 */
    @PostMapping("/api/admin/meetings/import")
    public Map<String, Object> importFile(@RequestParam("file") MultipartFile file, @RequestParam boolean preview,
                                          @RequestParam(defaultValue = "{}") String info) throws IOException {
        Inputs.check(file.getSize() <= 10L * 1024 * 1024, "逐字稿不能超过 10 MB");
        String content = TextFiles.decode(file.getBytes());
        List<TranscriptParser.Line> lines = TranscriptParser.parse(content);
        Inputs.check(!lines.isEmpty(), "没有识别到发言内容");
        if (preview) {
            return Db.map("total", lines.size(),
                    "withoutSpeaker", lines.stream().filter(line -> line.speaker() == null).count(),
                    "withoutTime", lines.stream().filter(line -> line.startMs() == null).count(),
                    "lines", lines.subList(0, Math.min(50, lines.size())));
        }
        JsonNode body = db.parse(info);
        LocalDateTime heldAt = Inputs.optionalTime(body, "heldAt", "会议时间");
        Inputs.check(heldAt != null, "请填写会议时间");
        String name = file.getOriginalFilename() == null ? "逐字稿" : file.getOriginalFilename();
        return Db.map("id", meetings.create(Inputs.text(body, "title", "会议名称", 255),
                body.hasNonNull("projectId") ? Inputs.id(body.get("projectId"), "项目") : null, heldAt,
                Inputs.cut(name, 255), Db.hash(content), lines));
    }

    @PostMapping("/api/admin/meetings/{id}/extract")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> extract(@PathVariable long id) {
        background.start("meeting:" + id, () -> meetings.extract(id));
        return Db.map("accepted", true);
    }

    @DeleteMapping("/api/admin/meetings/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        meetings.delete(id);
        return Db.map("deleted", true);
    }

    @GetMapping("/api/admin/tasks")
    public List<Map<String, Object>> allTasks() {
        return tasks.all();
    }

    @PostMapping("/api/admin/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createTask(@RequestBody JsonNode body) {
        return Db.map("id", tasks.create(body));
    }

    @PatchMapping("/api/admin/tasks/{id}")
    public Map<String, Object> manageTask(@PathVariable long id, @RequestBody JsonNode body) {
        tasks.manage(id, body);
        return Db.map("saved", true);
    }

    // ---- 个人入口：负责人只取自登录会话，不接受请求参数 ----

    @GetMapping("/api/me/tasks")
    public List<Map<String, Object>> myTasks() {
        return tasks.mine(Actor.userId());
    }

    @PostMapping("/api/me/tasks/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable long id, @RequestBody JsonNode body) {
        tasks.answer(id, Actor.userId(), true, body);
        return Db.map("saved", true);
    }

    @PostMapping("/api/me/tasks/{id}/reject")
    public Map<String, Object> reject(@PathVariable long id, @RequestBody JsonNode body) {
        tasks.answer(id, Actor.userId(), false, body);
        return Db.map("saved", true);
    }

    @PatchMapping("/api/me/tasks/{id}")
    public Map<String, Object> progress(@PathVariable long id, @RequestBody JsonNode body) {
        tasks.progress(id, Actor.userId(), body);
        return Db.map("saved", true);
    }
}
