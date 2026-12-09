package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.HostedSettings;
import us.bringardner.fsh.ShellContext;
import us.bringardner.fsh.commands.Connect;
import us.bringardner.fsh.exec.Programs;

/**
 * A hosted shell (Console.hosted): the server's disk, programs and environment are not the
 * shell's. Each test tries to get at what a person at a web page must not reach.
 */
public class TestHostedConsole {

	/** a file of the server's with something in it, which no command of the shell may show */
	private Path secret;
	private Console console;
	private ByteArrayOutputStream out;
	private ByteArrayOutputStream err;

	@BeforeEach
	public void before() throws IOException {
		secret = Files.createTempFile("hosted-secret", ".txt");
		Files.writeString(secret, "TOP-SECRET-OF-THE-SERVER");
		console = Console.hosted(HostedSettings.builder().env("HOME", "/home/pat").env("USER", "pat").env("TERM", "xterm-256color").build());
		out = new ByteArrayOutputStream();
		err = new ByteArrayOutputStream();
		console.setStdOut(new PrintStream(out));
		console.setStdErr(new PrintStream(err));
		console.setStdIn(new ByteArrayInputStream(new byte[0]));
	}

	@AfterEach
	public void after() throws IOException {
		for(String at : console.connections().keySet().toArray(new String[0])) {
			if( !at.equals("/")) {
				console.disconnect(at);
			}
		}
		Files.deleteIfExists(secret);
	}

	private int run(String command) {
		out.reset();
		err.reset();
		return console.executeScript(command);
	}

	private String out() {
		return out.toString(StandardCharsets.UTF_8);
	}

	private String err() {
		return err.toString(StandardCharsets.UTF_8);
	}

	@Test
	public void startsOnAnEmptyRootNotTheServersDisk() throws IOException {
		assertTrue(console.isHosted());
		assertNotNull(console.hostedSettings());
		assertEquals(0, run("pwd"));
		assertEquals("/", out().trim(), "no home folder in the root: it starts at /");
		assertEquals(0, run("ls /"));
		assertEquals("", out().trim(), "the root is empty, not the server's /");
		assertEquals(0, run("mkdir /work && echo hello > /work/a.txt && cat /work/a.txt"), err());
		assertEquals("hello", out().trim());
		// (the shell's own folder stays out of the server's disk)
		assertFalse(Files.exists(Path.of("/work")), "nothing was made on the server's disk");
	}

	@Test
	public void theServersFilesCantBeReached() {
		String name = secret.toString();
		int status = run("cat " + name);
		assertNotEquals(0, status, "cat of a server file");
		assertFalse((out() + err()).contains("TOP-SECRET"), "the file's text was shown");
		assertNotEquals(0, run("ls " + secret.getParent()));
		assertNotEquals(0, run("cd " + secret.getParent()));
		assertNotEquals(0, run("test -e " + name));
		assertNotEquals(0, run("source " + name));
		assertFalse((out() + err()).contains("TOP-SECRET"));
		// (a path that climbs out of the root stays in it)
		assertNotEquals(0, run("cat /../../.." + name));
		assertFalse((out() + err()).contains("TOP-SECRET"));
	}

	@Test
	public void theServersEnvironmentIsNotTheShells() {
		assertEquals(0, run("printenv"));
		String env = out();
		assertTrue(env.contains("HOME=/home/pat"), env);
		assertTrue(env.contains("USER=pat"), env);
		for(String key : System.getenv().keySet()) {
			if( key.equals("HOME") || key.equals("USER") || key.equals("TERM") || key.equals("SHLVL") || key.equals("PWD") || key.equals("_") ) {
				continue;
			}
			assertFalse(env.contains("\n" + key + "=") || env.startsWith(key + "="), key + " came from the server");
		}
		assertEquals(0, run("echo \"[$PATH]\""));
		assertEquals("[]", out().trim(), "no PATH of the server");
	}

	@Test
	public void noProgramOfTheSystemRuns() throws IOException {
		assertNotEquals(0, run("/bin/echo hello"));
		assertEquals("", out().trim());
		assertNotEquals(0, run("sh -c 'echo hello'"));
		assertEquals("", out().trim());
		// (the one place programs start in refuses, whatever found the program)
		ShellContext sc = new ShellContext(console);
		out.reset();
		err.reset();
		assertEquals(126, Programs.execute(List.of("/bin/echo", "hello"), sc));
		assertEquals("", out().trim());
		assertTrue(err().contains("can't be run"), err());
	}

	@Test
	public void commandsThatActOnTheServerAreNotThere() {
		for(String cmd : new String[] {"kill -9 1", "exec ls", "ulimit -a", "umask", "enable -n ls", "suspend", "bind -l",
				"cred", "hostname", "whoami", "uname"}) {
			assertEquals(127, run(cmd), cmd + " is a command here");
			assertEquals("", out().trim(), cmd);
		}
		// (the ordinary ones are, and so is edit: an editor runs on the session's own terminal)
		assertNotEquals(127, run("edit --list"));
		assertEquals(0, run("echo ok"));
		assertEquals("ok", out().trim());
	}

	@Test
	public void theServersDiskCantBeConnected() {
		for(String id : new String[] {"fileproxy", "file", "local", "FILE"}) {
			assertEquals(1, run("connect " + id + " /disk"), id);
			assertTrue(err().contains("isn't available in this shell"), err());
		}
	}

	@Test
	public void otherFileSystemsConnectUnderTheRoot() throws IOException {
		assertEquals(0, run("connect memory /mem"), err());
		assertEquals(0, run("echo data > /mem/x && cat /mem/x"), err());
		assertEquals("data", out().trim());
		assertEquals(0, run("disconnect /mem"), err());
	}

	@Test
	public void aKeyFileIsTheUsersOwnAndOnlyFromTheirFolder() throws IOException {
		java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("own");
		try {
			java.nio.file.Files.writeString(dir.resolve("k.pem"), "key");
			java.nio.file.Files.createDirectories(dir.resolve("dom/tony"));
			java.nio.file.Files.writeString(dir.resolve("dom/tony/k.pem"), "home key");
			us.bringardner.parley.files.FileSource top = new us.bringardner.parley.files.tree.ConfinedFileSourceFactory(
					us.bringardner.parley.files.FileSource.of(dir.toFile())).root();
			String real = dir.toRealPath().resolve("k.pem").toString();
			// the folder is the area's top, or the user's home below it: ~/x, x and /x name files of the folder
			for(boolean home : new boolean[] {false, true}) {
				us.bringardner.parley.files.FileSource folder = home ? top.getChild("dom").getChild("tony") : top;
				Console c = Console.hosted(HostedSettings.builder().privateFolder(folder).build());
				ShellContext sc = new ShellContext(c);
				String where = home ? "/dom/tony/k.pem" : "/k.pem";
				for(String value : home ? new String[] {"~/k.pem", "k.pem", "/dom/tony/k.pem"} : new String[] {"~/k.pem", "/k.pem", "k.pem"}) {
					Properties p = new Properties();
					p.setProperty("identityFile", value);
					assertEquals(java.util.Set.of("identityFile"), Connect.ownFiles(sc, p), value);
					Object setting = p.get("identityFile");
					assertTrue(setting instanceof us.bringardner.parley.files.FileSource, value);
					us.bringardner.parley.files.FileSource f = (us.bringardner.parley.files.FileSource) setting;
					assertEquals(where, f.getAbsolutePath(), value);
					try (java.io.InputStream in = f.getInputStream()) {
						assertEquals(home ? "home key" : "key", new String(in.readAllBytes()), value);
					}
				}
				// a path in the shell's own file system is that file, wherever in it (.. stops at the top)
				String[][] elsewhere = home
						? new String[][] {{"../k.pem", "/dom/k.pem"}, {"/k.pem", "/k.pem"}, {"~/../../../k.pem", "/k.pem"}, {"/dom/tony/../../k.pem", "/k.pem"}}
						: new String[][] {{"../k.pem", "/k.pem"}, {"~/../../k.pem", "/k.pem"}};
				for(String[] v : elsewhere) {
					Properties p = new Properties();
					p.setProperty("identityFile", v[0]);
					assertEquals(java.util.Set.of("identityFile"), Connect.ownFiles(sc, p), v[0]);
					assertEquals(v[1], ((us.bringardner.parley.files.FileSource) p.get("identityFile")).getAbsolutePath(), v[0]);
				}
				// the server's own path is just a name inside the area, never the server's file
				Properties p = new Properties();
				p.setProperty("identityFile", real);
				assertEquals(java.util.Set.of("identityFile"), Connect.ownFiles(sc, p), real);
				assertFalse(((us.bringardner.parley.files.FileSource) p.get("identityFile")).exists(), real);
			}
		} finally {
			java.nio.file.Files.deleteIfExists(dir.resolve("dom/tony/k.pem"));
			java.nio.file.Files.deleteIfExists(dir.resolve("dom/tony"));
			java.nio.file.Files.deleteIfExists(dir.resolve("dom"));
			java.nio.file.Files.deleteIfExists(dir.resolve("k.pem"));
			java.nio.file.Files.deleteIfExists(dir);
		}
	}

	@Test
	public void secretsAndFilesOfTheServerCantBeNamedInSettings() {
		Properties p = new Properties();
		p.setProperty("host", "example.org");
		p.setProperty("password", "typed");
		assertNull(Connect.hostedProblem(p), "ordinary settings");
		p.setProperty("password", "@prompt:");
		assertNull(Connect.hostedProblem(p), "the person's own prompt");
		for(String value : new String[] {"@file:/etc/passwd", "@env:HOME", "@keychain:parley/sftp/root@x", "@keystore:x"}) {
			p.setProperty("password", value);
			assertNotNull(Connect.hostedProblem(p), value);
		}
		p.setProperty("password", "typed");
		for(String key : new String[] {"identityFile", "knownHosts", "keyStore", "trustStore", "privateKeyPath", "dir"}) {
			Properties q = new Properties();
			q.putAll(p);
			q.setProperty(key, "/home/tomcat/.ssh/id_rsa");
			assertNotNull(Connect.hostedProblem(q), key);
		}
		assertEquals(1, run("connect memory password=@file:" + secret + " /mem2"));
		assertTrue(err().contains("isn't available in this shell"), err());
		assertFalse((out() + err()).contains("TOP-SECRET"));
	}

	@Test
	public void processSubstitutionUsesNoFilesOfTheServer() {
		assertNotEquals(0, run("cat <(echo hi)"));
		assertEquals("", out().trim());
	}

	@Test
	public void noOtherUserOfTheServerIsKnown() {
		assertEquals(0, run("echo ~"));
		assertEquals("/home/pat", out().trim());
		assertEquals(0, run("echo ~root"));
		assertEquals("~root", out().trim(), "~user stays as typed");
		assertEquals(1, run("compgen -u"), "none found, as bash says it");
		assertEquals("", out().trim(), "no users listed");
	}

	@Test
	public void noHistoryFileIsKept() {
		assertEquals(0, run("echo \"[$HISTFILE]\""));
		assertEquals("[]", out().trim());
	}

	@Test
	public void twoHostedShellsDontShareAFileSystem() throws IOException {
		assertEquals(0, run("echo mine > /mine.txt && cat /mine.txt"), err());
		Console other = Console.hosted(HostedSettings.builder().build());
		ByteArrayOutputStream o = new ByteArrayOutputStream();
		other.setStdOut(new PrintStream(o));
		other.setStdErr(new PrintStream(new ByteArrayOutputStream()));
		other.setStdIn(new ByteArrayInputStream(new byte[0]));
		assertEquals(0, other.executeScript("ls /"));
		assertEquals("", o.toString(StandardCharsets.UTF_8).trim(), "another person's shell sees nothing of mine");
	}

	@Test
	public void browseAndViewNeedATerminalOfTheSession() throws Exception {
		// (a hosted shell with no terminal of its own can't run them, and never takes the server's)
		assertEquals(1, run("browse"));
		assertTrue(err().contains("no browser can run here"), err());
		assertEquals(0, run("echo x > /f.txt"), err());
		assertEquals(0, run("view /f.txt"), err());
	}
}
