package com.anindra.path.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * The recycle bin: list snapshots of deleted/revoked records, inspect one,
 * restore it, or purge it permanently. Reads need any admin token/session;
 * restore and purge are writes, so the filter's scope check applies and every
 * action lands in the audit trail beside the delete that created the snapshot.
 */
@RestController
@RequestMapping("/admin/deleted")
@RequiredArgsConstructor
public class DeletedController {

    private final DeletedRecordService deleted;
    private final AuditService audit;

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String entity_type,
                                          @RequestParam(defaultValue = "false") boolean include_restored,
                                          @RequestParam(defaultValue = "100") int limit) {
        return deleted.list(entity_type, include_restored, limit);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return deleted.get(id);
    }

    @PostMapping("/{id}/restore")
    public Map<String, Object> restore(@PathVariable long id) {
        Map<String, Object> result = deleted.restore(id);
        audit.record("deleted.restore", result.get("entity_type") + ":" + result.get("entity_id"),
                Map.of("deleted_id", id, "restored_entity_id", String.valueOf(result.get("restored_entity_id"))));
        return result;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> purge(@PathVariable long id) {
        Map<String, Object> before = deleted.purge(id);
        audit.record("deleted.purge", before.get("entity_type") + ":" + before.get("entity_id"),
                Map.of("deleted_id", id));
        return Map.of("purged", true, "id", id);
    }
}
