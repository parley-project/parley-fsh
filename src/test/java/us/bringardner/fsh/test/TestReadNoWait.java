package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;

/**
 * read -t 0 says whether there is input without reading it: as bash, the end of the input is input too, so a
 * file (empty or not), a here-string and /dev/null are all ready, and a pipe that has sent nothing yet is not.
 */
public class TestReadNoWait {

	/** what code printed, run in a shell of its own with a memory file system at /mem */
	private static String run(String code) {
		Console c = new Console();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(new ByteArrayOutputStream()));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		c.executeScript("connect memory /mem >/dev/null; "+code);
		return out.toString().replace("\r", "");
	}

	@Test
	public void aFileWithTextIsReady() {
		assertEquals("rc=0\n", run("echo hi > /mem/a; read -t 0 x < /mem/a; echo rc=$?"));
	}

	@Test
	public void anEmptyFileIsReadyForItsEndIsInput() {
		assertEquals("rc=0\n", run(": > /mem/e; read -t 0 x < /mem/e; echo rc=$?"));
	}

	@Test
	public void aHereStringIsReady() {
		assertEquals("rc=0\n", run("read -t 0 x <<< hello; echo rc=$?"));
	}

	@Test
	public void devNullIsReadyForItsEndIsInput() {
		assertEquals("rc=0\n", run("read -t 0 x < /dev/null; echo rc=$?"));
	}

	@Test
	public void aPipeThatHasSentNothingYetIsNotReadyAndNothingIsRead() {
		assertEquals("rc=1\n", run("{ sleep 0.3; echo hi; } | { read -t 0 x; echo rc=$?; }"));
	}

	@Test
	public void readingTheInputAfterwardsStillGetsIt() {
		// (read -t 0 does not take what it asks about)
		assertEquals("rc=0 line=hi\n", run("echo hi > /mem/a; { read -t 0 x; echo -n rc=$?; read y; echo \" line=$y\"; } < /mem/a"));
	}
}
