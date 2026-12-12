package demo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class WorkStudyApplication {
    private static final Map<String, List<String>> FIELDS = Map.of(
        "categories", List.of("name"), "jobs", List.of("category_id", "title", "description"),
        "resumes", List.of("student", "name", "skills"), "applications", List.of("job_id", "resume_id", "reason"),
        "workers", List.of(), "hours", List.of("worker_id", "worked_on", "hours_value"),
        "work_logs", List.of("worker_id", "worked_on", "content"),
        "scholarships", List.of("title", "description"),
        "scholarship_requests", List.of("scholarship_id", "resume_id", "reason"),
        "feedback", List.of("resume_id", "content")
    );
    private final JdbcTemplate db;

    public WorkStudyApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(WorkStudyApplication.class, args); }

    @GetMapping("/{module}")
    public List<Map<String, Object>> list(@PathVariable String module) {
        fields(module);
        if (module.equals("workers")) {
            return db.queryForList("""
                SELECT w.*, r.student, r.name, j.title, COALESCE(
                    (SELECT SUM(h.hours_value) FROM hours h WHERE h.worker_id=w.id),0) AS total_hours
                FROM workers w JOIN applications a ON w.application_id=a.id JOIN resumes r ON a.resume_id=r.id
                JOIN jobs j ON a.job_id=j.id ORDER BY w.id DESC
                """);
        }
        return db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void create(@PathVariable String module, @RequestBody Map<String, Object> payload) {
        var columns = editable(module);
        var args = values(columns, payload);
        requireActiveWorker(module, args);
        String marks = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", columns) + ") VALUES (" + marks + ")", args.toArray());
    }

    @PutMapping("/{module}/{id}")
    @Transactional
    public void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> payload) {
        var columns = editable(module);
        var args = values(columns, payload);
        requireActiveWorker(module, args);
        args.add(id);
        String assignments = String.join(",", columns.stream().map(column -> column + "=?").toList());
        int changed = db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?" + guard(module), args.toArray());
        if (changed == 0) unavailable(module, id);
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String module, @PathVariable long id) {
        editable(module);
        if (db.update("DELETE FROM " + module + " WHERE id=?" + guard(module), id) == 0) unavailable(module, id);
    }

    record Decision(Boolean approved, String opinion) {}
    record Reply(String reply) {}

    @PostMapping("/{module}/{id}/decision")
    @Transactional
    public void decide(@PathVariable String module, @PathVariable long id, @RequestBody Decision decision) {
        if (!approval(module)) throw error(HttpStatus.NOT_FOUND, "审批模块不存在");
        if (decision.approved() == null) throw error(HttpStatus.BAD_REQUEST, "请选择审批结果");
        String outcome = decision.approved() ? "APPROVED" : "REJECTED";
        int changed = db.update("UPDATE " + module + " SET status=?, opinion=? WHERE id=? AND status='PENDING'",
            outcome, required(decision.opinion(), 1000), id);
        if (changed == 0) unavailable(module, id);
        if (module.equals("applications") && decision.approved()) {
            db.update("INSERT INTO workers (application_id) VALUES (?)", id);
        }
    }

    @PostMapping("/workers/{id}/end")
    public void end(@PathVariable long id) {
        if (db.update("UPDATE workers SET active=FALSE WHERE id=? AND active=TRUE", id) == 0) unavailable("workers", id);
    }

    @PostMapping("/feedback/{id}/reply")
    public void reply(@PathVariable long id, @RequestBody Reply reply) {
        if (db.update("UPDATE feedback SET reply=? WHERE id=?", required(reply.reply(), 1000), id) == 0) unavailable("feedback", id);
    }

    private void requireActiveWorker(String module, List<Object> args) {
        if (!module.equals("hours") && !module.equals("work_logs")) return;
        var rows = db.queryForList("SELECT active FROM workers WHERE id=? FOR UPDATE", args.get(0));
        if (rows.isEmpty() || !Boolean.TRUE.equals(rows.get(0).get("active"))) {
            throw error(HttpStatus.CONFLICT, "只能为在岗人员登记工时或工作记录");
        }
    }

    private ArrayList<Object> values(List<String> columns, Map<String, Object> payload) {
        var result = new ArrayList<Object>();
        for (String column : columns) {
            Object input = payload.get(column);
            if (column.endsWith("_id")) {
                try {
                    long id = Long.parseLong(String.valueOf(input));
                    if (id > 0) { result.add(id); continue; }
                } catch (NumberFormatException ignored) {}
                throw error(HttpStatus.BAD_REQUEST, "请选择有效的关联记录");
            }
            if (column.equals("worked_on")) {
                try {
                    LocalDate day = LocalDate.parse(String.valueOf(input));
                    if (day.getYear() >= 1000 && day.getYear() <= 9999) { result.add(day); continue; }
                } catch (DateTimeParseException ignored) {}
                throw error(HttpStatus.BAD_REQUEST, "工作日期无效");
            }
            if (column.equals("hours_value")) {
                String text = String.valueOf(input);
                if (text.matches("[0-9]{1,2}(\\.[0-9]{1,2})?")) {
                    BigDecimal hours = new BigDecimal(text);
                    if (hours.signum() > 0 && hours.compareTo(BigDecimal.valueOf(24)) <= 0) { result.add(hours); continue; }
                }
                throw error(HttpStatus.BAD_REQUEST, "工时须大于零且不超过 24 小时，最多两位小数");
            }
            result.add(required(input, switch (column) {
                case "student" -> 80;
                case "name", "title" -> 120;
                default -> 1000;
            }));
        }
        return result;
    }

    private String required(Object value, int limit) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= limit) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, "文本须填写且不能超过 " + limit + " 字符");
    }

    private boolean approval(String module) { return module.equals("applications") || module.equals("scholarship_requests"); }
    private String guard(String module) { return approval(module) ? " AND status='PENDING'" : module.equals("feedback") ? " AND reply IS NULL" : ""; }

    private List<String> fields(String module) {
        var columns = FIELDS.get(module);
        if (columns == null) throw error(HttpStatus.NOT_FOUND, "模块不存在");
        return columns;
    }

    private List<String> editable(String module) {
        var columns = fields(module);
        if (columns.isEmpty()) throw error(HttpStatus.METHOD_NOT_ALLOWED, "在岗记录由岗位审批生成");
        return columns;
    }

    private void unavailable(String module, long id) {
        if (db.queryForList("SELECT id FROM " + module + " WHERE id=?", id).isEmpty()) {
            throw error(HttpStatus.NOT_FOUND, "记录不存在");
        }
        throw error(HttpStatus.CONFLICT, "当前记录状态不允许此操作");
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> handle(ResponseStatusException problem) {
        return ResponseEntity.status(problem.getStatusCode()).body(Map.of("error", problem.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() {
        return Map.of("error", "编号或申请重复，选项无效，或记录仍被其他数据引用");
    }
}
