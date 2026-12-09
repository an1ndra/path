package com.anindra.path.mcp;

import com.anindra.path.domain.ClientKey;
import com.anindra.path.domain.McpCall;
import com.anindra.path.repo.McpCallRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Writes one row per {@code tools/call}. Failures are swallowed: a logging problem must
 * never turn a working tool call into an error, the same rule the audit trail follows.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class McpCallLogger {

    private final McpCallRepository calls;

    public void record(ClientKey key, String serverSlug, String tool, boolean ok, long latencyMs,
                       int requestBytes, int responseBytes, String errorCode, String errorMessage,
                       String requestId) {
        try {
            McpCall row = new McpCall();
            if (key != null) {
                row.setKeyId(key.getId());
                row.setKeyName(key.getName());
            }
            row.setServerSlug(truncate(serverSlug, 64));
            row.setTool(truncate(tool, 128));
            row.setOk(ok);
            row.setLatencyMs((int) Math.min(Integer.MAX_VALUE, latencyMs));
            row.setRequestBytes(requestBytes);
            row.setResponseBytes(responseBytes);
            row.setErrorCode(truncate(errorCode, 64));
            row.setErrorMessage(truncate(errorMessage, 512));
            row.setRequestId(truncate(requestId, 64));
            calls.save(row);
        } catch (Exception e) {
            log.warn("MCP call log write failed: {}", e.getMessage());
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
