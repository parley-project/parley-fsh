package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;
import us.bringardner.parley.files.sftp.ElevatableFileSourceFactory;

/**
 * sudo cmd: the files of a connection that allows it are reached through its elevated side (here a
 * second memory file system holding what only the elevated user sees), as bash's sudo does for the
 * command and not for the redirects of its line.
 */
public class TestSudo {

	/** a file system with an elevated twin: the same paths, other content */
	public static class Elevatable extends MemoryFileSourceFactory implements ElevatableFileSourceFactory {
		private static final long serialVersionUID = 1L;
		boolean allowed = true;
		final MemoryFileSourceFactory twin = new MemoryFileSourceFactory();
		int elevatedCalls;

		@Override
		public boolean isElevationAllowed() {
			return allowed;
		}

		@Override
		public FileSourceFactory elevated() throws IOException {
			elevatedCalls++;
			twin.connect(new Properties());
			return twin;
		}
	}

	private static final class Result {
		String out;
		String err;
		int status;
	}

	private static Elevatable connected(Console c, String at) throws Exception {
		Elevatable f = new Elevatable();
		f.connect(new Properties());
		assertTrue(c.connectAt(f.listRoots()[0], at));
		return f;
	}

	private static Result run(Console c, String code) {
		Result r = new Result();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		// (fsh's own cat, cp, ls ... : where the system has them they are its programs, which can't see a connection)
		r.status = c.executeScript("shopt -s fshutils; "+code);
		r.out = out.toString();
		r.err = err.toString();
		return r;
	}

	private static void put(FileSourceFactory f, String path, String text) throws Exception {
		FileSource file = f.createFileSource(path);
		if( file.getParentFile() != null ) {
			file.getParentFile().mkdirs();
		}
		try (OutputStream o = file.getOutputStream()) {
			o.write(text.getBytes());
		}
	}

	private static String read(FileSourceFactory f, String path) throws Exception {
		FileSource file = f.createFileSource(path);
		if( !file.exists()) {
			return null;
		}
		try (java.io.InputStream in = file.getInputStream()) {
			return new String(in.readAllBytes());
		}
	}

	/** without sudo the person's files are seen; sudo shows the elevated user's */
	@Test
	public void sudoReachesTheElevatedFiles() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo1");
		put(f, "/seen.txt", "plain");
		put(f.twin.listRoots()[0].getFileSourceFactory(), "/seen.txt", "plain");
		put(f.twin, "/secret.txt", "root only");
		Result r = run(c, "cat /sudo1/secret.txt");
		assertFalse(r.status == 0, "the person can't see it: "+r.out);
		r = run(c, "sudo cat /sudo1/secret.txt");
		assertEquals("", r.err);
		assertEquals("root only", r.out);
		assertEquals(0, r.status);
		assertEquals(1, f.elevatedCalls);
		// (sudo is for one command)
		r = run(c, "cat /sudo1/secret.txt");
		assertFalse(r.status == 0, r.out);
	}

	/** a current directory in the connection and relative names are the elevated ones too */
	@Test
	public void relativeNamesAndTheCurrentDirectory() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo2");
		put(f.twin, "/secret.txt", "root only");
		put(f.twin, "/dir/inner.txt", "inner");
		Result r = run(c, "cd /sudo2; sudo cat secret.txt; sudo ls; sudo cat dir/inner.txt; sudo pwd");
		assertEquals("", r.err);
		assertEquals("root onlydir\nsecret.txt\ninner/sudo2\n", r.out.replace("\r", ""));
	}

	/** as bash: the redirects of the line are the person's; sudo sh -c elevates them */
	@Test
	public void redirectsAreTheShellsNotSudos() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo3");
		put(f.twin, "/secret.txt", "root only");
		Result r = run(c, "sudo cat < /sudo3/secret.txt");
		assertFalse(r.status == 0, "the redirect is opened as the person: "+r.out);
		r = run(c, "sudo sh -c 'cat < /sudo3/secret.txt > /sudo3/copy.txt'");
		assertEquals("", r.err);
		assertEquals(0, r.status);
		assertEquals("root only", read(f.twin, "/copy.txt"));
		assertEquals(null, read(f, "/copy.txt"), "written as the elevated user, not the person");
	}

	/** a pipe inside sudo sh -c runs elevated in each stage */
	@Test
	public void pipeStagesAreElevated() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo4");
		put(f.twin, "/secret.txt", "root only");
		Result r = run(c, "sudo sh -c 'cat /sudo4/secret.txt | cat'");
		assertEquals("", r.err);
		assertEquals("root only", r.out);
	}

	/** one command with files on two connections: each side through its own elevated connection */
	@Test
	public void twoConnectionsInOneCommand() throws Exception {
		Console c = new Console();
		Elevatable a = connected(c, "/sudo5a");
		Elevatable b = connected(c, "/sudo5b");
		put(a.twin, "/in.txt", "from a");
		Result r = run(c, "sudo cp /sudo5a/in.txt /sudo5b/out.txt");
		assertEquals("", r.err);
		assertEquals(0, r.status);
		assertEquals("from a", read(b.twin, "/out.txt"));
		assertEquals(null, read(b, "/out.txt"));
	}

	/** where a connection does not allow it sudo is the system's, as before */
	@Test
	public void notAllowedIsTheSystemsSudo() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo6");
		f.allowed = false;
		put(f.twin, "/secret.txt", "root only");
		Result r = run(c, "sudo cat /sudo6/secret.txt");
		assertEquals(0, f.elevatedCalls);
		assertFalse(r.out.contains("root only"), r.out);
	}

	/** a program of the system (cat where fshutils is off) can't see the connection: sudo says so instead of the system's sudo failing */
	@Test
	public void aSystemProgramIsSaidSo() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo7");
		put(f.twin, "/secret.txt", "root only");
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		int status = c.executeScript("shopt -u fshutils; enable -n cat; sudo cat /sudo7/secret.txt");
		assertEquals(126, status, err.toString());
		assertTrue(err.toString().contains("sudo: cat is a program of the local system"), err.toString());
		assertTrue(err.toString().contains("/sudo7"), err.toString());
		assertTrue(err.toString().contains("shopt -s fshutils"), err.toString());
		assertEquals(0, f.elevatedCalls);
		assertFalse(out.toString().contains("root only"), out.toString());
	}

	/** a program of the local system given a connection's file says so (126), with or without sudo, instead of its own "No such file" */
	@Test
	public void aSystemProgramOnAConnectedPathIsSaidSo() throws Exception {
		Console c = new Console();
		connected(c, "/sudo8");
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		int status = c.executeScript("shopt -u fshutils; enable -n cat; cat /sudo8/secret.txt");
		assertEquals(126, status, err.toString());
		assertTrue(err.toString().contains("cat is a program of the local system, so it can't reach /sudo8 (shopt -s fshutils makes it fsh's own)"), err.toString());
		assertEquals("", out.toString());
	}

	/** chmod changes the nine permission bits of a file on a connection, and sudo chmod does it on the elevated side */
	@Test
	public void chmodOnAConnectedFile() throws Exception {
		Console c = new Console();
		Elevatable f = connected(c, "/sudo9");
		put(f, "/a.txt", "x");
		put(f.twin, "/b.txt", "y");
		Result r = run(c, "chmod 640 /sudo9/a.txt; ls -l /sudo9/a.txt");
		assertEquals("", r.err);
		assertTrue(r.out.contains("-rw-r-----"), r.out);
		r = run(c, "chmod o+r,g+w /sudo9/a.txt; ls -l /sudo9/a.txt");
		assertEquals("", r.err);
		assertTrue(r.out.contains("-rw-rw-r--"), r.out);
		r = run(c, "chmod -v 4755 /sudo9/a.txt");
		assertTrue(r.err.contains("setuid, setgid and sticky"), r.err);
		assertEquals(1, r.status);
		// (the elevated side's file: sudo chmod reaches it through the elevated connection)
		r = run(c, "sudo chmod 600 /sudo9/b.txt; sudo ls -l /sudo9/b.txt");
		assertEquals("", r.err);
		assertTrue(r.out.contains("-rw-------"), r.out);
		assertTrue(f.elevatedCalls > 0);
	}

	/** a connection that can't be elevated says so, naming it */
	@Test
	public void aFailureNamesTheConnection() throws Exception {
		Console c = new Console();
		Elevatable f = new Elevatable() {
			private static final long serialVersionUID = 1L;
			@Override
			public FileSourceFactory elevated() throws IOException {
				throw new IOException("sudo: a password is required");
			}
		};
		f.connect(new Properties());
		assertTrue(c.connectAt(f.listRoots()[0], "/sudo7"));
		Result r = run(c, "sudo cat /sudo7/x");
		assertFalse(r.status == 0);
		assertTrue(r.err.contains("/sudo7") && r.err.contains("a password is required"), r.err);
	}
}
