package io.github.augustinlr17.localhardwarebridge.dtos;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Metadata recorded for a simulated (mock / dry-run) print job.
 * Stored in an in-memory bounded ring buffer and returned by
 * {@code GET /printer/mock/jobs} when global mock mode is enabled.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MockPrintJobDTO {
    private String jobId;
    private String id;
    private String type;
    private String printerName;
    private String format;
    private int qty;
    private int payloadBytes;
    private String url;
    private Boolean duplex;
    private Boolean color;
    private String paperTray;
    private boolean dryRun;
    private long timestamp;
}
