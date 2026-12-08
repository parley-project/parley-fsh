package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.HostedSettings;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.tree.ConfinedFileSourceFactory;

/** A hosted shell whose / is a folder of the server, and a server folder connected under it. */
public class TestHostedFolders {

	@TempDir
	File temp;

	private Console console;
	private ByteArrayOutputStream out;
	private ByteArrayOutputStream err;
	private File home;
	private File shared;

	@BeforeEach
	public void before() throws IOException {
		home = new File(temp, "home");
		shared = new File(temp, "shared");
		assertTrue(home.mkdirs());
		assertTrue(shared.mkdirs());
		Files.writeString(new File(temp, "secret.txt").toPath(), "TOP-SECRET-OF-THE-SERVER");
		Files.writeString(new File(shared, "doc.txt").toPath(), "shared-doc");
		FileSource top = new ConfinedFileSourceFactory(FileSource.of(home)).root();
		FileSource readOnly = new ConfinedFileSourceFactory(FileSource.of(shared), 0, true).root();
		console = Console.hosted(HostedSettings.builder().root(top).mount("shared", readOnly)
				.env("HOME", "/").env("USER", "pat").env("TERM", "xterm-256color").build());
		out = new ByteArrayOutputStream();
		err = new ByteArrayOutputStream();
		console.setStdOut(new PrintStream(out));
		console.setStdErr(new PrintStream(err));
		console.setStdIn(new ByteArrayInputStream(new byte[0]));
	}

	@AfterEach
	public void after() throws IOException {
		for(String at : console.connections().keySet().toArray(new String[0])) {
			if( !at.equals("/") ) {
				console.disconnect(at);
			}
		}
	}

	private int run(String command) {
		out.reset();
		err.reset();
		return console.executeScript(command);
	}

	private String out() {
		return out.toString(StandardCharsets.UTF_8);
	}

	@Test
	public void thePersistedFolderIsTheTopAndWhatIsWrittenStays() throws Exception {
		assertEquals(0, run("echo kept > a.txt; pwd"));
		assertEquals("/", out().trim());
		assertEquals("kept\n", Files.readString(new File(home, "a.txt").toPath()));
	}

	@Test
	public void nothingAboveTheFolderCanBeNamed() throws Exception {
		run("cat ../secret.txt");
		assertFalse(out().contains("TOP-SECRET"), out());
		run("cat ../../../../" + temp.getAbsolutePath() + "/secret.txt");
		assertFalse(out().contains("TOP-SECRET"), out());
		run("cd /; cd ..; pwd");
		assertEquals("/", out().trim());
		run("ls " + temp.getAbsolutePath());
		assertFalse(out().contains("secret"), out());
	}

	@Test
	public void aLinkOutOfTheFolderIsNotThere() throws Exception {
		Files.createSymbolicLink(new File(home, "out").toPath(), new File(temp, "secret.txt").toPath());
		assertNotEquals(0, run("cat out"));
		assertFalse(out().contains("TOP-SECRET"), out());
		run("ls");
		assertFalse(out().contains("out"), out());
	}

	@Test
	public void aSymbolicLinkCantBeMade() throws Exception {
		assertNotEquals(0, run("ln -s /etc/passwd p"));
		assertFalse(Files.exists(new File(home, "p").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
	}

	@Test
	public void aReadOnlyServerFolderIsReadableAndNotWritable() throws Exception {
		assertEquals(0, run("cat /shared/doc.txt"));
		assertEquals("shared-doc", out().trim());
		assertNotEquals(0, run("echo x > /shared/new.txt"));
		assertFalse(new File(shared, "new.txt").exists());
		assertNotEquals(0, run("rm /shared/doc.txt"));
		assertTrue(new File(shared, "doc.txt").exists());
		run("cat /shared/../secret.txt");
		assertFalse(out().contains("TOP-SECRET"), out());
	}

	@Test
	public void aMountIsOneNameNotAPath() {
		org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
				() -> HostedSettings.builder().mount("a/b", null));
		org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
				() -> HostedSettings.builder().mount("..", null));
	}
}
