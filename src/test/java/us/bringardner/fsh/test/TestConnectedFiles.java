package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;

/**
 * The commands that once handled only local files, on a connected file system (the memory one, whose files
 * keep permissions, an owner and a group): mkdir -m, cp's mode, stat, find -perm/-user/-group, chown, chgrp.
 */
public class TestConnectedFiles {

	private static String[] run(String code) {
		Console c = new Console();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		int status = c.executeScript("shopt -s fshutils; connect memory /mem >/dev/null; "+code);
		return new String[] {out.toString(), err.toString(), ""+status};
	}

	@Test
	public void mkdirModeIsAppliedOnAConnection() {
		String[] r = run("mkdir -m 750 /mem/d; stat -c %a /mem/d");
		assertEquals("", r[1]);
		assertEquals("750", r[0].trim());
	}

	@Test
	public void statSaysTheRealPermissions() {
		String[] r = run("echo x > /mem/a; chmod 640 /mem/a; stat -c '%a %A' /mem/a");
		assertEquals("", r[1]);
		assertEquals("640 -rw-r-----", r[0].trim());
	}

	@Test
	public void cpGivesANewFileTheSourcesModeLessGroupAndOtherWrite() {
		String[] r = run("echo x > /mem/a; chmod 777 /mem/a; cp /mem/a /mem/b; stat -c %a /mem/b");
		assertEquals("", r[1]);
		assertEquals("755", r[0].trim());
	}

	@Test
	public void findByPermission() {
		String[] r = run("mkdir /mem/w; echo x > /mem/w/a; echo x > /mem/w/b; chmod 600 /mem/w/a; chmod 644 /mem/w/b; "
				+ "echo exact:; find /mem/w -type f -perm 600; echo all:; find /mem/w -type f -perm -044; echo any:; find /mem/w -type f -perm /044 | sort");
		assertEquals("", r[1]);
		assertEquals("exact:\n/mem/w/a\nall:\n/mem/w/b\nany:\n/mem/w/b", r[0].trim());
	}

	/** the memory file system, as Unix, lets only the superuser give a file away */
	private static boolean superuser() {
		return "root".equals(System.getProperty("user.name"));
	}

	@Test
	public void chownAndChgrpWithNumbers() {
		org.junit.jupiter.api.Assumptions.assumeTrue(superuser(), "only the superuser gives a file away");
		String[] r = run("echo x > /mem/a; chown 1001:1002 /mem/a; echo rc=$?; find /mem -user 1001 -group 1002");
		assertEquals("", r[1]);
		assertTrue(r[0].contains("rc=0"), r[0]);
		assertTrue(r[0].contains("/mem/a"), r[0]);
		r = run("echo x > /mem/a; chgrp 1003 /mem/a; echo rc=$?; find /mem -group 1003");
		assertEquals("", r[1]);
		assertTrue(r[0].contains("rc=0") && r[0].contains("/mem/a"), r[0]);
	}

	@Test
	public void chownGivesTheFileSourceTheName() {
		org.junit.jupiter.api.Assumptions.assumeTrue(superuser(), "only the superuser gives a file away");
		// (what a name means is the file system's to say: a server's passwd file, the operating system for a local file)
		String[] r = run("echo x > /mem/a; chown ann:staff /mem/a; echo rc=$?; find /mem -user ann -group staff");
		assertEquals("", r[1]);
		assertTrue(r[0].contains("rc=0") && r[0].contains("/mem/a"), r[0]);
	}

	@Test
	public void chownByAPersonWhoIsNotTheSuperuserIsRefused() {
		org.junit.jupiter.api.Assumptions.assumeFalse(superuser(), "the superuser may");
		String[] r = run("echo x > /mem/a; chown ann /mem/a");
		assertEquals("1", r[2]);
		assertTrue(r[1].contains("chown: changing ownership of '/mem/a': Operation not permitted"), r[1]);
	}

	@Test
	public void chownNeedsAnOperand() {
		String[] r = run("chown root");
		assertEquals("1", r[2]);
		assertTrue(r[1].contains("chown: missing operand after 'root'"), r[1]);
	}

	@Test
	public void testOptionsThatAConnectedFileSystemCantAnswerAreFalse() {
		String[] r = run("echo x > /mem/a; for o in -b -c -p -S -u -g -k; do test $o /mem/a && echo \"$o true\"; done; test -e /mem/a && echo here");
		assertEquals("", r[1]);
		assertEquals("here", r[0].trim());
	}

	@Test
	public void testNIsFalseForAFileNotChangedSinceItWasRead() {
		String[] r = run("echo x > /mem/a; test -N /mem/a; echo rc=$?; test -N /mem/missing; echo rc=$?");
		assertEquals("", r[1]);
		assertTrue(r[0].contains("rc=1") && !r[0].contains("rc=0"), r[0]);
	}

	@Test
	public void bindReadsAnInputrcOnAConnectedFileSystem() {
		// (this console has no line editor, so bind only warns; what matters is that the file was found)
		String[] r = run("echo '\"\\C-xq\": clear-screen' > /mem/inputrc; bind -f /mem/inputrc; echo rc=$?");
		assertTrue(r[0].contains("rc=0"), r[0]+r[1]);
		assertFalse(r[1].contains("cannot read"), r[1]);
		r = run("bind -f /mem/none; echo rc=$?");
		assertTrue(r[1].contains("bind: /mem/none: cannot read"), r[1]);
		assertTrue(r[0].contains("rc=1"), r[0]);
	}

	@Test
	public void whichFindsAFileOnAConnectedFileSystem() {
		String[] r = run("echo x > /mem/prog; chmod +x /mem/prog; which /mem/prog; echo rc=$?; which /mem/none; echo rc=$?");
		assertEquals("", r[1]);
		assertEquals("/mem/prog\nrc=0\nrc=1", r[0].trim().replace("\r", ""));
	}

	@org.junit.jupiter.api.io.TempDir
	java.nio.file.Path tmp;

	@Test
	public void linksOfTheLocalFileSystemThroughTheFileSource() throws Exception {
		String d = tmp.toString();
		String[] r = run("echo x > "+d+"/t; ln -s t "+d+"/ok; ln -s gone "+d+"/dangling; ls -l "+d+" | sort; readlink "+d+"/ok; rm "+d+"/ok "+d+"/dangling; ls "+d);
		assertEquals("", r[1]);
		assertTrue(r[0].matches("(?s).*\\blrw\\S* .* dangling -> gone\\n.*"), r[0]);
		assertTrue(r[0].contains(" ok -> t"), r[0]);
		assertTrue(r[0].contains("\nt\n") || r[0].endsWith("\nt\n") || r[0].trim().endsWith("t"), r[0]);
		assertTrue(java.nio.file.Files.exists(tmp.resolve("t")));
		assertFalse(java.nio.file.Files.exists(tmp.resolve("ok"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
		assertFalse(java.nio.file.Files.exists(tmp.resolve("dangling"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
	}
}
