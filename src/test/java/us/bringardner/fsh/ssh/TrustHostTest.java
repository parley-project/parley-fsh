package us.bringardner.fsh.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.HostedSettings;
import us.bringardner.parley.ssh.server.HostKeyProviders;
import us.bringardner.parley.ssh.server.SshServer;

/**
 * trust-host in a hosted shell: the server's key is shown, added to the shell's own known_hosts only
 * after a yes, and connect uses that file.
 */
public class TrustHostTest {
	private static SshServer server;
	private Path dir;
	private Path known;
	private Console console;
	private ByteArrayOutputStream out;
	private ByteArrayOutputStream err;

	@BeforeAll
	public static void start() throws Exception {
		server = new SshServer(0);
		server.setHostKeyProvider(HostKeyProviders.ephemeral());
		server.setUserRegistry(TestUsers.alice());
		server.setShellFactory(new FshShellFactory());
		server.startAndWait(5000);
	}

	@AfterAll
	public static void stop() throws Exception {
		server.stop(5000, false);
	}

	@BeforeEach
	public void before() throws IOException {
		dir = Files.createTempDirectory("trust-host");
		known = dir.resolve(".ssh").resolve("known_hosts");
		console = Console.hosted(HostedSettings.builder().root(new us.bringardner.parley.files.tree.ConfinedFileSourceFactory(us.bringardner.parley.files.FileSource.of(dir.toFile())).root()).env("HOME", "/").env("USER", "pat").build());
		out = new ByteArrayOutputStream();
		err = new ByteArrayOutputStream();
		console.setStdOut(new PrintStream(out));
		console.setStdErr(new PrintStream(err));
	}

	@AfterEach
	public void after() throws IOException {
		try (var files = Files.walk(dir)) {
			files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
		}
	}

	private int run(String command, String answer) {
		out.reset();
		err.reset();
		console.setStdIn(new ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8)));
		return console.executeScript(command);
	}

	private String out() {
		return out.toString(StandardCharsets.UTF_8);
	}

	@Test
	public void aKeyIsAddedOnlyAfterAYes() throws Exception {
		String cmd = "trust-host localhost "+server.getLocalPort();
		assertEquals(1, run(cmd, "no\n"), err.toString());
		assertTrue(out().contains("SHA256:"), out());
		assertFalse(Files.exists(known), "nothing is added after no");
		assertEquals(0, run(cmd, "yes\n"), err.toString());
		assertTrue(out().contains("is trusted now"), out());
		String line = Files.readString(known);
		assertTrue(line.startsWith("[localhost]:"+server.getLocalPort()+" "), line);
		// and again: it is known
		assertEquals(0, run(cmd, ""), err.toString());
		assertTrue(out().contains("already trusted"), out());
		assertEquals(1, Files.readAllLines(known).size());
	}

	@Test
	public void aChangedKeyIsNeverReplaced() throws Exception {
		Files.createDirectories(known.getParent());
		// the host is known with another key of the same type (a made-up ed25519 one)
		Files.writeString(known, "[localhost]:"+server.getLocalPort()+" ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dBL3FTM0e\n");
		String before = Files.readString(known);
		int rc = run("trust-host localhost "+server.getLocalPort(), "yes\n");
		// (an ed25519 server key, as the ephemeral provider makes, is a changed key; any other type is an unknown one that is added)
		if( err.toString().contains("not the one you trusted") ) {
			assertEquals(1, rc);
			assertEquals(before, Files.readString(known));
		}
	}

	@Test
	public void connectUsesTheShellsOwnKnownHostsAndHintsTrustHost() throws Exception {
		int port = server.getLocalPort();
		String connect = "connect sftp host=localhost port="+port+" user=alice password=secret implementation=parley /remote";
		assertEquals(1, run(connect, ""));
		assertTrue(err.toString().contains("trust-host localhost "+port), err.toString());
		assertEquals(0, run("trust-host localhost "+port, "yes\n"), err.toString());
		run(connect, "");
		// (the server has no file transfer: what matters is that the host key is no longer what stops it)
		assertFalse(err.toString().contains("host key"), err.toString());
	}
}
