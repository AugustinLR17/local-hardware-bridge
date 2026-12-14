package io.github.augustinlr17.localhardwarebridge;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.awt.TrayIcon;

import static org.junit.Assert.*;

/**
 * Unit tests for OS notification command safety in {@link GUI} and
 * CLI argument parsing ({@code --mock}, {@code --dry-run}) in {@link Launcher}.
 */
public class GuiNotificationSanitizationTest {

    private String originalMockProp;
    private String originalServerProp;

    @Before
    public void setUp() {
        originalMockProp = System.getProperty("lhb.mock");
        originalServerProp = System.getProperty("lhb.server");
        System.clearProperty("lhb.mock");
        System.clearProperty("lhb.server");
    }

    @After
    public void tearDown() {
        restoreProp("lhb.mock", originalMockProp);
        restoreProp("lhb.server", originalServerProp);
    }

    private static void restoreProp(String key, String value) {
        if (value != null) {
            System.setProperty(key, value);
        } else {
            System.clearProperty(key);
        }
    }

    @Test
    public void sanitizeNotificationText_stripsControlCharsAndNewlines() {
        assertEquals("", GUI.sanitizeNotificationText(null));
        assertEquals("Line1 Line2", GUI.sanitizeNotificationText("Line1\r\nLine2"));
        assertEquals("Clean text", GUI.sanitizeNotificationText("\u0000Clean\u0007\ttext\u001B\u007F"));
    }

    @Test
    public void buildMacOsNotificationScript_preventsNewlineAndQuoteInjection() {
        String script = GUI.buildMacOsNotificationScript(
                "Title\"Bad\nLine",
                "Msg\"\\end\r\ndo shell script \"evil\"",
                TrayIcon.MessageType.INFO);

        assertFalse("AppleScript must be single-line (no LF)", script.contains("\n"));
        assertFalse("AppleScript must be single-line (no CR)", script.contains("\r"));
        assertTrue(script.startsWith("display notification \""));
        assertTrue(script.contains("\\\""));
        assertTrue(script.contains("\\\\"));
    }

    @Test
    public void buildLinuxNotifyCommand_includesDoubleDashSeparator() {
        String[] cmd = GUI.buildLinuxNotifyCommand("-t", "--icon=evil\nmsg", TrayIcon.MessageType.ERROR);
        assertEquals("notify-send", cmd[0]);
        assertEquals("-u", cmd[1]);
        assertEquals("critical", cmd[2]);
        assertEquals("--", cmd[3]);
        assertEquals("-t", cmd[4]);
        assertEquals("--icon=evil msg", cmd[5]);
    }

    @Test
    public void launcherParseCliArgs_enablesMockModeForMockAndDryRunFlags() {
        Launcher.parseCliArgs(new String[]{"--mock"});
        assertEquals("true", System.getProperty("lhb.mock"));

        System.clearProperty("lhb.mock");
        Launcher.parseCliArgs(new String[]{"--dry-run", "--server"});
        assertEquals("true", System.getProperty("lhb.mock"));
        assertEquals("true", System.getProperty("lhb.server"));
    }
}
