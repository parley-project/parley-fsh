package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.sftp.SftpFileSourceFactory;

/**
 * sudo in fsh against a real OpenSSH server (not started here: the test is skipped unless it is told
 * where): -Dparley.sudo.test.port=2222 -Dparley.sudo.test.user=tester -Dparley.sudo.test.key=/path/to/key.
 * The user there has passwordless sudo; /srv/rootonly (a folder only root can enter) holds secret.txt
 * with the text "top secret".
 */
public class TestSudoRealServer {

	private static final String PORT = System.getProperty("parley.sudo.test.port");
	private static final String USER = System.getProperty("parley.sudo.test.user", "tester");
	private static final String KEY = System.getProperty("parley.sudo.test.key");

	private static final class Result {
		String out;
		String err;
		int status;
	}

	private static Result run(Console c, String code) {
		Result r = new Result();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		r.status = c.executeScript("shopt -s fshutils; "+code);
		r.out = out.toString();
		r.err = err.toString();
		return r;
	}

	/** the person is refused, sudo cat reads it, and a redirect on the line stays the person's as in bash */
	@Test
	public void sudoOnARealServer() throws Exception {
		assumeTrue(PORT != null && KEY != null, "no real server given (parley.sudo.test.port and .key)");
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		f.setHost("127.0.0.1");
		f.setPort(Integer.parseInt(PORT));
		f.setUser(USER);
		f.setPrivateKeyFileName(KEY);
		f.setStrictHostKeyChecking("no");
		f.setImplementation("parley");
		f.setElevate("true");
		try {
			assertTrue(f.connect());
			Console c = new Console();
			FileSource top = f.listRoots()[0];
			assertTrue(c.connectAt(top, "/prod"));

			Result r = run(c, "cat /prod/srv/rootonly/secret.txt");
			assertFalse(r.status == 0, "the person is refused: "+r.out);
			assertFalse(r.out.contains("top secret"), r.out);

			r = run(c, "sudo cat /prod/srv/rootonly/secret.txt");
			assertEquals("", r.err);
			assertEquals(0, r.status);
			assertEquals("top secret", r.out.trim());

			// the redirect of the line is opened by fsh as the person, as bash does
			r = run(c, "sudo cat < /prod/srv/rootonly/secret.txt");
			assertFalse(r.status == 0, "a redirect is not elevated: "+r.out);

			// sudo sh -c elevates it; what it writes is root's
			r = run(c, "sudo sh -c 'cat < /prod/srv/rootonly/secret.txt > /prod/srv/rootonly/copy.txt'");
			assertEquals("", r.err);
			assertEquals(0, r.status);
			r = run(c, "sudo cat /prod/srv/rootonly/copy.txt");
			assertEquals("top secret", r.out.trim());
			r = run(c, "sudo rm /prod/srv/rootonly/copy.txt");
			assertEquals(0, r.status, r.err);
		} finally {
			f.disConnect();
		}
	}

	/** sudo chmod changes the permissions of a root's file on the server; the person can't */
	@Test
	public void sudoChmodOnARealServer() throws Exception {
		assumeTrue(PORT != null && KEY != null, "no real server given (parley.sudo.test.port and .key)");
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		f.setHost("127.0.0.1");
		f.setPort(Integer.parseInt(PORT));
		f.setUser(USER);
		f.setPrivateKeyFileName(KEY);
		f.setStrictHostKeyChecking("no");
		f.setImplementation("parley");
		f.setElevate("true");
		try {
			assertTrue(f.connect());
			Console c = new Console();
			assertTrue(c.connectAt(f.listRoots()[0], "/prod"));
			Result r = run(c, "sudo sh -c 'cat < /prod/srv/rootonly/secret.txt > /prod/srv/rootonly/mode.txt'");
			assertEquals(0, r.status, r.err);
			try {
				r = run(c, "sudo chmod 640 /prod/srv/rootonly/mode.txt; sudo ls -l /prod/srv/rootonly/mode.txt");
				assertEquals("", r.err);
				assertTrue(r.out.contains("-rw-r-----"), r.out);
				r = run(c, "sudo chmod o+r,g-r /prod/srv/rootonly/mode.txt; sudo ls -l /prod/srv/rootonly/mode.txt");
				assertEquals("", r.err);
				assertTrue(r.out.contains("-rw----r--"), r.out);
				r = run(c, "chmod 600 /prod/srv/rootonly/mode.txt");
				assertFalse(r.status == 0, "the person can't: "+r.out);
			} finally {
				run(c, "sudo rm /prod/srv/rootonly/mode.txt");
			}
		} finally {
			f.disConnect();
		}
	}

	/** mkdir -m, ln -s, readlink, df, cp's mode, stat, find and sudo chown/chgrp on a real server (OpenSSH's sftp-server) */
	@Test
	public void connectedFileCommandsOnARealServer() throws Exception {
		assumeTrue(PORT != null && KEY != null, "no real server given (parley.sudo.test.port and .key)");
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		f.setHost("127.0.0.1");
		f.setPort(Integer.parseInt(PORT));
		f.setUser(USER);
		f.setPrivateKeyFileName(KEY);
		f.setStrictHostKeyChecking("no");
		f.setImplementation("parley");
		f.setElevate("true");
		try {
			assertTrue(f.connect());
			Console c = new Console();
			assertTrue(c.connectAt(f.listRoots()[0], "/prod"));
			String d = "/prod/home/"+USER+"/connected-cmds";
			run(c, "rm -rf "+d);
			try {
				Result r = run(c, "mkdir -m 750 "+d+"; stat -c %a "+d);
				assertEquals("", r.err);
				assertEquals("750", r.out.trim());

				r = run(c, "echo hi > "+d+"/a; chmod 700 "+d+"/a; cp "+d+"/a "+d+"/b; stat -c %a "+d+"/b");
				assertEquals("", r.err);
				assertEquals("700", r.out.trim());

				r = run(c, "find "+d+" -type f -perm 700 | sort");
				assertEquals("", r.err);
				assertEquals(d+"/a\n"+d+"/b", r.out.trim());

				r = run(c, "ln -s a "+d+"/lnk; readlink "+d+"/lnk");
				assertEquals("", r.err);
				assertEquals("a", r.out.trim());

				r = run(c, "df "+d);
				assertEquals("", r.err);
				assertEquals(0, r.status);
				assertTrue(r.out.contains("Filesystem") && r.out.contains(d), r.out);

				// test -O -G -r are answered for the person on the server
				r = run(c, "test -O "+d+"/b && echo mine; test -G "+d+"/b && echo group; test -r "+d+"/b && echo readable");
				assertEquals("mine\ngroup\nreadable", r.out.trim().replace("\r", ""));
				assertEquals("", r.err);

				// only root can give a file away: the person is refused, sudo does it
				r = run(c, "chown 0:0 "+d+"/a");
				assertFalse(r.status == 0, "the person can't: "+r.out);
				assertTrue(r.err.contains("chown:"), r.err);
				r = run(c, "sudo chown 0:0 "+d+"/a; ls -l "+d+"/a");
				assertEquals("", r.err);
				assertTrue(r.out.contains(" root "), r.out);
				// (now root's, and 700: not the person's, and not readable by them)
				r = run(c, "test -O "+d+"/a || echo notmine; test -r "+d+"/a || echo unreadable");
				assertEquals("notmine\nunreadable", r.out.trim().replace("\r", ""));
				r = run(c, "find "+d+" -user root");
				assertEquals(d+"/a", r.out.trim());
				// names are the server's: root is found in its passwd file, nobodyhere is not
				r = run(c, "sudo chown root:root "+d+"/b; ls -l "+d+"/b");
				assertEquals("", r.err);
				assertTrue(r.out.contains(" root  root"), r.out);
				r = run(c, "sudo chown nobodyhere "+d+"/b");
				assertFalse(r.status == 0, r.out);
				assertTrue(r.err.contains("invalid user: 'nobodyhere'"), r.err);
				r = run(c, "sudo chgrp 0 "+d+"/b; echo rc=$?");
				assertTrue(r.out.contains("rc=0") || r.err.contains("chgrp:"), r.out+r.err);
			} finally {
				run(c, "sudo rm -rf "+d);
			}
		} finally {
			f.disConnect();
		}
	}

	// a server whose sudo wants a password: -Dparley.sudo.pwtest.port, .user, .key and .password (see parley-files-sftp-parley-ssh's SftpSudoRealServerTest)
	private static final String PW_PORT = System.getProperty("parley.sudo.pwtest.port");
	private static final String PW_USER = System.getProperty("parley.sudo.pwtest.user", "pwtester");
	private static final String PW_KEY = System.getProperty("parley.sudo.pwtest.key");
	private static final String PW = System.getProperty("parley.sudo.pwtest.password");

	private static SftpFileSourceFactory connectPw(String elevatePassword) throws Exception {
		assumeTrue(PW_PORT != null && PW_KEY != null && PW != null, "no password-sudo server given (parley.sudo.pwtest.*)");
		SftpFileSourceFactory f = new SftpFileSourceFactory();
		f.setHost("127.0.0.1");
		f.setPort(Integer.parseInt(PW_PORT));
		f.setUser(PW_USER);
		f.setPrivateKeyFileName(PW_KEY);
		f.setStrictHostKeyChecking("no");
		f.setImplementation("parley");
		f.setElevate("true");
		f.setElevatePassword(elevatePassword);
		assertTrue(f.connect());
		return f;
	}

	/** where sudo wants a password and the connection has it (elevatePassword), sudo cat works */
	@Test
	public void sudoWithAPasswordSetting() throws Exception {
		SftpFileSourceFactory f = connectPw(PW);
		try {
			Console c = new Console();
			assertTrue(c.connectAt(f.listRoots()[0], "/prod"));
			Result r = run(c, "sudo cat /prod/srv/rootonly/secret.txt");
			assertEquals("", r.err);
			assertEquals(0, r.status);
			assertEquals("top secret", r.out.trim());
		} finally {
			f.disConnect();
		}
	}

	/** with no password and nobody to ask (a script) sudo says it could not ask, and does not wait */
	@Test
	public void sudoNeedingAPasswordInAScriptSaysSo() throws Exception {
		SftpFileSourceFactory f = connectPw(null);
		try {
			Console c = new Console();
			assertTrue(c.connectAt(f.listRoots()[0], "/prod"));
			Result r = run(c, "sudo cat /prod/srv/rootonly/secret.txt");
			assertFalse(r.status == 0, r.out);
			assertFalse(r.out.contains("top secret"), r.out);
			assertTrue(r.err.toLowerCase().contains("sudo"), r.err);
			assertFalse(r.err.contains(PW), "the password is never printed");
		} finally {
			f.disConnect();
		}
	}
}
