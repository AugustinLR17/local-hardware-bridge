package io.github.augustinlr17.localhardwarebridge.websocketservices;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.augustinlr17.localhardwarebridge.dtos.Config;
import io.github.augustinlr17.localhardwarebridge.dtos.MockPrintJobDTO;
import io.github.augustinlr17.localhardwarebridge.responses.PrintDocument;
import io.github.augustinlr17.localhardwarebridge.responses.PrintResult;
import io.github.augustinlr17.localhardwarebridge.services.ConfigService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Unit tests for mock / dry-run printing, virtual printer resolution,
 * bounded mock-job ring buffer, Base64/URL validation, and {@code qty} bounds.
 */
public class PrinterWebSocketServiceMockAndValidationTest {

    private static final ObjectMapper mapper = new ObjectMapper();
    private ConfigService configService;
    private String originalJson;
    private PrinterWebSocketService service;

    @Before
    public void setUp() throws Exception {
        configService = ConfigService.getInstance();
        originalJson = configService.getConfig().toJson();

        Config fresh = new Config();
        fresh.getPrinter().setEnabled(true);
        fresh.getPrinter().setMockMode(true);
        fresh.getPrinter().setFallbackToDefault(false);
        fresh.getPrinter().setAutoAddUnknownType(false);
        configService.loadFromJson(fresh.toJson());

        service = new PrinterWebSocketService();
    }

    @After
    public void tearDown() throws Exception {
        if (originalJson != null) {
            configService.loadFromJson(originalJson);
        }
    }

    @Test
    public void dryRun_directVirtualPrinterRawJobSucceedsAndRecordsMetadata() throws Exception {
        String raw = Base64.getEncoder().encodeToString("^XA^FO50,50^FDTest^FS^XZ".getBytes(StandardCharsets.UTF_8));
        PrintDocument doc = mapper.readValue(
                "{\"type\":\"Mock-ZPL-Label\",\"raw_content\":\"" + raw + "\",\"id\":\"lbl-1\",\"qty\":2}",
                PrintDocument.class);

        PrintResult res = service.printDocument(doc);

        assertTrue(res.getSuccess());
        assertEquals(Boolean.TRUE, res.getDryRun());
        assertEquals("Mock-ZPL-Label", res.getPrinterName());
        assertEquals("lbl-1", res.getId());
        assertNotNull(res.getJobId());

        List<MockPrintJobDTO> jobs = service.getMockJobs();
        assertEquals(1, jobs.size());
        assertEquals("raw", jobs.get(0).getFormat());
        assertEquals(2, jobs.get(0).getQty());
        assertEquals(24, jobs.get(0).getPayloadBytes());
        assertTrue(jobs.get(0).isDryRun());
    }

    @Test
    public void dryRun_perJobFlagWorksWhenGlobalMockModeOff() throws Exception {
        configService.getConfig().getPrinter().setMockMode(false);
        configService.getConfig().getPrinter().getMappings().add(
                new Config.PrinterMapping("INVOICE", "Office-Laser-Printer", false, true, 0));

        String pdfB64 = Base64.getEncoder().encodeToString("%PDF-1.4\n%%EOF".getBytes(StandardCharsets.US_ASCII));
        PrintDocument doc = mapper.readValue(
                "{\"type\":\"INVOICE\",\"file_content\":\"" + pdfB64 + "\",\"dry_run\":true,\"id\":\"inv-9\"}",
                PrintDocument.class);

        PrintResult res = service.printDocument(doc);

        assertTrue(res.getSuccess());
        assertEquals(Boolean.TRUE, res.getDryRun());
        assertEquals("Office-Laser-Printer", res.getPrinterName());
        assertEquals(1, service.getMockJobs().size());
        assertEquals("pdf", service.getMockJobs().get(0).getFormat());
    }

    @Test
    public void qtyValidation_rejectsZeroNegativeAndOver1000() throws Exception {
        String raw = Base64.getEncoder().encodeToString("OK".getBytes(StandardCharsets.UTF_8));

        for (int badQty : new int[]{0, -1, 1001, 999999}) {
            PrintDocument doc = mapper.readValue(
                    "{\"type\":\"Mock-A4-Laser\",\"raw_content\":\"" + raw + "\",\"qty\":" + badQty + "}",
                    PrintDocument.class);
            PrintResult res = service.printDocument(doc);
            assertFalse("qty=" + badQty + " must be rejected", res.getSuccess());
            assertTrue(res.getMessage().contains("Invalid qty"));
        }

        // Boundary qty=1000 succeeds
        PrintDocument okDoc = mapper.readValue(
                "{\"type\":\"Mock-A4-Laser\",\"raw_content\":\"" + raw + "\",\"qty\":1000}",
                PrintDocument.class);
        PrintResult okRes = service.printDocument(okDoc);
        assertTrue(okRes.getSuccess());
        assertEquals(1, service.getMockJobs().size());
    }

    @Test
    public void dryRun_rejectsInvalidBase64MissingContentAndUnsupportedUrlScheme() throws Exception {
        PrintDocument badB64 = mapper.readValue(
                "{\"type\":\"Mock-A4-Laser\",\"raw_content\":\"!!!not-base64!!!\"}",
                PrintDocument.class);
        PrintResult r1 = service.printDocument(badB64);
        assertFalse(r1.getSuccess());
        assertTrue(r1.getMessage().contains("Invalid Base64"));

        PrintDocument emptyDoc = mapper.readValue(
                "{\"type\":\"Mock-A4-Laser\"}",
                PrintDocument.class);
        PrintResult r2 = service.printDocument(emptyDoc);
        assertFalse(r2.getSuccess());

        PrintDocument fileScheme = mapper.readValue(
                "{\"type\":\"Mock-A4-Laser\",\"url\":\"file:///etc/passwd.pdf\"}",
                PrintDocument.class);
        PrintResult r3 = service.printDocument(fileScheme);
        assertFalse(r3.getSuccess());
        assertTrue(r3.getMessage().contains("Unsupported URL scheme"));

        PrintDocument unmapped = mapper.readValue(
                "{\"type\":\"UNKNOWN_TYPE\",\"url\":\"https://example.com/doc.pdf\"}",
                PrintDocument.class);
        PrintResult r4 = service.printDocument(unmapped);
        assertFalse(r4.getSuccess());
        assertTrue(r4.getMessage().contains("No printer mapping"));
    }

    @Test
    public void mockJobsRingBuffer_boundedTo100EntriesAndClearable() throws Exception {
        String raw = Base64.getEncoder().encodeToString("TICKET".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i <= 115; i++) {
            PrintDocument doc = mapper.readValue(
                    "{\"type\":\"Mock-Thermal-80mm\",\"raw_content\":\"" + raw + "\",\"id\":\"job-" + i + "\"}",
                    PrintDocument.class);
            PrintResult res = service.printDocument(doc);
            assertTrue(res.getSuccess());
        }

        List<MockPrintJobDTO> jobs = service.getMockJobs();
        assertEquals(PrinterWebSocketService.MAX_MOCK_JOBS, jobs.size());
        assertEquals("job-16", jobs.get(0).getId());
        assertEquals("job-115", jobs.get(jobs.size() - 1).getId());

        int cleared = service.clearMockJobs();
        assertEquals(100, cleared);
        assertTrue(service.getMockJobs().isEmpty());
    }

    @Test
    public void printResult_dryRunOmittedWhenNullIncludedWhenSet() throws Exception {
        PrintResult normal = new PrintResult(true, "Success", "id-1", "HP");
        String normalJson = mapper.writeValueAsString(normal);
        assertFalse("dryRun must be omitted from JSON when null", normalJson.contains("dryRun"));

        PrintResult sim = new PrintResult(true, "Simulated", "id-2", "Mock-A4-Laser", "job-uuid", false);
        sim.setDryRun(true);
        String simJson = mapper.writeValueAsString(sim);
        assertTrue(simJson.contains("\"dryRun\":true"));
    }

    @Test
    public void maxPayloadBytes_rejectsOversizedBase64CleanlyAndAllowsBoundaryAndWhitespace() throws Exception {
        configService.getConfig().getPrintJobs().setMaxPayloadBytes(64);

        // 1. Exact boundary (64 bytes) succeeds
        byte[] okBytes = new byte[64];
        java.util.Arrays.fill(okBytes, (byte) 'A');
        String okB64 = Base64.getEncoder().encodeToString(okBytes);
        PrintDocument boundaryDoc = mapper.readValue(
                "{\"type\":\"Mock-Thermal-80mm\",\"raw_content\":\"" + okB64 + "\",\"id\":\"ok-64\"}",
                PrintDocument.class);
        PrintResult boundaryRes = service.printDocument(boundaryDoc);
        assertTrue("Exact 64-byte payload must succeed", boundaryRes.getSuccess());

        // 2. Whitespace-wrapped Base64 within limit succeeds
        String wrappedB64 = okB64.substring(0, 32) + "\\n" + okB64.substring(32);
        PrintDocument wrappedDoc = mapper.readValue(
                "{\"type\":\"Mock-Thermal-80mm\",\"raw_content\":\"" + wrappedB64 + "\",\"id\":\"ok-wrap\"}",
                PrintDocument.class);
        PrintResult wrappedRes = service.printDocument(wrappedDoc);
        assertTrue("Whitespace-wrapped valid payload within limit must succeed", wrappedRes.getSuccess());

        // 3. 1 byte over limit (65 bytes) rejected cleanly with failure PrintResult
        byte[] overByOne = new byte[65];
        java.util.Arrays.fill(overByOne, (byte) 'B');
        String overByOneB64 = Base64.getEncoder().encodeToString(overByOne);
        PrintDocument overDoc = mapper.readValue(
                "{\"type\":\"Mock-Thermal-80mm\",\"raw_content\":\"" + overByOneB64 + "\",\"id\":\"over-65\"}",
                PrintDocument.class);
        PrintResult overRes = service.printDocument(overDoc);
        assertFalse("65-byte payload must be rejected when maxPayloadBytes=64", overRes.getSuccess());
        assertTrue("Error message must mention maxPayloadBytes: " + overRes.getMessage(),
                overRes.getMessage().contains("Payload exceeds maxPayloadBytes limit"));

        // 4. Massively oversized Base64 rejected before decode
        String hugeB64 = "A".repeat(4096);
        PrintDocument hugeDoc = mapper.readValue(
                "{\"type\":\"Mock-A4-Laser\",\"file_content\":\"" + hugeB64 + "\",\"url\":\"huge.pdf\",\"id\":\"huge-1\"}",
                PrintDocument.class);
        PrintResult hugeRes = service.printDocument(hugeDoc);
        assertFalse("Oversized file_content must be rejected", hugeRes.getSuccess());
        assertTrue("Error message must mention maxPayloadBytes: " + hugeRes.getMessage(),
                hugeRes.getMessage().contains("Payload exceeds maxPayloadBytes limit"));
    }
}
