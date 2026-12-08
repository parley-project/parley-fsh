package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.fsh.commands.SavedConnections;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.credentials.CredentialException;
import us.bringardner.parley.files.credentials.CredentialProvider;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.credentials.CredentialRequest;
import us.bringardner.parley.files.credentials.Credentials;

/**
 * connect -save, connect NAME, connect -f FILE and the folder the connections are saved in.
 */
public class TestConnectSaved extends AbstractConsoleTest {

	/** A keychain that keeps its secrets in memory, so a test never touches the real one. */
	static final class MemoryKeychain implements CredentialProvider {
		final Map<String, String> secrets = new HashMap<>();

		@Override
		public String scheme() {
			return "keychain";
		}

		@Override
		public boolean isAvailable() {
			return true;
		}

		@Override
		public char[] resolve(CredentialRef ref, CredentialRequest request) throws CredentialException {
			String s = secrets.get(ref.locator());
			if( s == null ) {
				throw new CredentialException(ref, "not stored");
			}
			return s.toCharArray();
		}

		@Override
		public boolean canStore() {
			return true;
		}

		@Override
		public void store(CredentialRef ref, char[] secret) throws CredentialException {
			secrets.put(ref.locator(), new String(secret));
		}
	}

	private static File folder;
	private static File other;
	private static CredentialProvider savedKeychain;
	private static final MemoryKeychain keychain = new MemoryKeychain();
	private static String savedProperty;
	private static String dialogProperty;

	@BeforeAll
	public static void beforeAll() throws IOException {
		setup("ConnectTestFiles");
		folder = Files.createTempDirectory("fsh-saved-connections").toFile();
		other = Files.createTempDirectory("fsh-saved-other").toFile();
		savedProperty = System.getProperty(SavedConnections.FOLDER_PROPERTY);
		System.setProperty(SavedConnections.FOLDER_PROPERTY, folder.getAbsolutePath());
		// (a test never waits on a password dialog)
		dialogProperty = System.getProperty("parley.fsh.credentials.dialog");
		System.setProperty("parley.fsh.credentials.dialog", "false");
		savedKeychain = Credentials.get("keychain").orElse(null);
		Credentials.register(keychain);
	}

	@AfterAll
	public static void afterAll() throws IOException {
		disconnectMine();
		if( savedKeychain == null ) {
			Credentials.unregister("keychain");
		} else {
			Credentials.register(savedKeychain);
		}
		restore(SavedConnections.FOLDER_PROPERTY, savedProperty);
		restore("parley.fsh.credentials.dialog", dialogProperty);
		deleteAll(folder);
		deleteAll(other);
	}

	private static void restore(String key, String value) {
		if( value == null ) {
			System.clearProperty(key);
		} else {
			System.setProperty(key, value);
		}
	}

	private static void deleteAll(File f) throws IOException {
		File[] kids = f.listFiles();
		if( kids != null ) {
			for(File k : kids) {
				deleteAll(k);
			}
		}
		Files.deleteIfExists(f.toPath());
	}

	/** The paths these tests connect at; every test lets them go, so the next finds them free. */
	private static final String[] PATHS = {"/smem", "/elsewhere", "/moved", "/secrets"};

	private static void disconnectMine() throws IOException {
		for(String at : PATHS) {
			if( console.connections().containsKey(at)) {
				console.disconnect(at);
			}
		}
	}

	@BeforeEach
	public void before() throws IOException {
		disconnectMine();
		clearFolder();
	}

	@AfterEach
	public void after() throws IOException {
		console.isInteractive = false;
		disconnectMine();
	}

	private void clearFolder() throws IOException {
		File[] kids = folder.listFiles();
		if( kids != null ) {
			for(File k : kids) {
				deleteAll(k);
			}
		}
	}

	private static Properties load(File f) throws IOException {
		Properties ret = new Properties();
		try (InputStream in = Files.newInputStream(f.toPath())) {
			ret.load(in);
		}
		return ret;
	}

	/** the settings the file system mounted at where was connected with */
	private static Properties settingsAt(String where) throws IOException {
		return console.connections().get(where).getFileSourceFactory().getConnectProperties();
	}

	private ExecuteResult run(String cmd, String in) throws IOException {
		return executeCommand(cmd, in);
	}

	@Test
	public void saveListUseAndRemove() throws IOException {
		assertEquals(0, run("connect memory /smem", "").exitCode);

		ExecuteResult res = run("connect -save /smem mem1", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("saved /smem as mem1", res.getStdOut().trim());
		assertEquals("", res.getStdErr().trim());

		// one file in the folder, in the format -f reads, with the reserved keys
		Properties saved = load(new File(folder, "mem1.properties"));
		assertEquals("memory", saved.getProperty(SavedConnections.FACTORY_KEY));
		assertEquals("/smem", saved.getProperty(SavedConnections.PATH_KEY));
		assertNull(saved.getProperty(SavedConnections.NAME_KEY), "the name is the file's");

		// listed
		res = run("connect -s", "");
		assertEquals(0, res.exitCode);
		assertEquals("mem1 -> memory /smem", res.getStdOut().trim());

		// connect NAME connects it again where it was
		assertEquals(0, run("disconnect /smem", "").exitCode);
		res = run("connect mem1", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("memory connected as /smem", res.getStdOut().trim());
		assertEquals(0, run("ls /smem", "").exitCode, "the file system is connected there");
		assertEquals(0, run("disconnect /smem", "").exitCode);

		// removed
		res = run("connect -s -r mem1", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertFalse(new File(folder, "mem1.properties").exists());
		assertEquals("", run("connect -save", "").getStdOut().trim());
		res = run("connect mem1", "");
		assertEquals(2, res.exitCode, "no longer a name; the line is not a connect FACTORY PATH either");
	}

	@Test
	public void useWithAnotherPathAndSetting() throws IOException {
		assertEquals(0, run("connect memory name=first /smem", "").exitCode);
		assertEquals(0, run("connect -save /smem mem2", "").exitCode);
		assertEquals(0, run("disconnect /smem", "").exitCode);

		// a setting and a path typed after the name replace the saved ones, for this connection only
		ExecuteResult res = run("connect mem2 name=second /elsewhere", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("memory connected as /elsewhere", res.getStdOut().trim());
		assertEquals("second", settingsAt("/elsewhere").getProperty("name"));
		assertEquals(0, run("disconnect /elsewhere", "").exitCode);
		assertEquals("first", load(new File(folder, "mem2.properties")).getProperty("name"), "the saved one is unchanged");
	}

	@Test
	public void saveToFileAndConnectFromIt() throws IOException {
		File file = new File(other, "copy.properties");
		assertEquals(0, run("connect memory name=filed /smem", "").exitCode);

		ExecuteResult res = run("connect -save /smem copy -f "+file.getAbsolutePath(), "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertTrue(file.isFile());
		assertEquals(0, folder.listFiles().length, "nothing in the folder");
		Properties saved = load(file);
		assertEquals("copy", saved.getProperty(SavedConnections.NAME_KEY));
		assertEquals("", run("connect -save", "").getStdOut().trim(), "not in the list");
		assertEquals(0, run("disconnect /smem", "").exitCode);

		// the file says which file system and where; connect -f FILE needs nothing else
		res = run("connect -f "+file.getAbsolutePath(), "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("memory connected as /smem", res.getStdOut().trim());
		assertEquals("filed", settingsAt("/smem").getProperty("name"));
		assertEquals(0, run("disconnect /smem", "").exitCode);

		// and a path typed with it replaces the saved one
		res = run("connect -f "+file.getAbsolutePath()+" /moved", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("memory connected as /moved", res.getStdOut().trim());
	}

	@Test
	public void oldFormsStillWork() throws IOException {
		// the reserved keys of a saved file are not settings of the file system
		File file = new File(other, "plain.properties");
		Files.writeString(file.toPath(), "name=plain\nfsh.factory=memory\nfsh.path=/ignored\n");
		ExecuteResult res = run("connect memory -f "+file.getAbsolutePath()+" /smem", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("memory connected as /smem", res.getStdOut().trim());
		Properties settings = settingsAt("/smem");
		assertEquals("plain", settings.getProperty("name"));
		for(String k : settings.stringPropertyNames()) {
			assertFalse(k.startsWith("fsh."), k);
		}
	}

	@Test
	public void errors() throws IOException {
		ExecuteResult res = run("connect -save /nothing here", "");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdErr().contains("nothing is connected at /nothing"), res.getStdErr());

		assertEquals(0, run("connect memory /smem", "").exitCode);
		// the id of a file system can't be a name, nor can what isn't a name
		res = run("connect -save /smem memory", "");
		assertEquals(2, res.exitCode);
		assertTrue(res.getStdErr().contains("id of a file system"), res.getStdErr());
		res = run("connect -save /smem -bad", "");
		assertEquals(2, res.exitCode);
		res = run("connect -save /smem a/b", "");
		assertEquals(2, res.exitCode);
		assertEquals(0, folder.listFiles().length);

		// usage
		assertEquals(2, run("connect -save /smem", "").exitCode);
		assertEquals(2, run("connect -save -r", "").exitCode);
		assertEquals(2, run("connect -save -r a b", "").exitCode);
		res = run("connect -save -r nosuch", "");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdErr().contains("no saved connection called 'nosuch'"), res.getStdErr());

		// a name that exists, and nobody to ask: it is not replaced
		assertEquals(0, run("connect -save /smem keep", "").exitCode);
		long before = new File(folder, "keep.properties").length();
		res = run("connect -save /smem keep", "");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdErr().contains("already exists"), res.getStdErr());
		assertEquals(before, new File(folder, "keep.properties").length());
	}

	@Test
	public void replaceAsksWhenItCan() throws IOException {
		assertEquals(0, run("connect memory name=one /smem", "").exitCode);
		assertEquals(0, run("connect -save /smem again", "").exitCode);
		assertEquals(0, run("disconnect /smem", "").exitCode);
		assertEquals(0, run("connect memory name=two /smem", "").exitCode);

		console.isInteractive = true;
		ExecuteResult res = run("connect -save /smem again", "n\n");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdOut().contains("replace again?"), res.getStdOut());
		assertEquals("one", load(new File(folder, "again.properties")).getProperty("name"));

		res = run("connect -save /smem again", "y\n");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("two", load(new File(folder, "again.properties")).getProperty("name"));
	}

	@Test
	public void aSecretIsNeverSavedAsAValue() throws IOException {
		assertEquals(0, run("connect secretmem password=hunter2 user=tester host=h1 /smem", "").exitCode);

		// nobody to ask: nothing is saved
		ExecuteResult res = run("connect -save /smem sec", "");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdErr().contains("password"), res.getStdErr());
		assertFalse(new File(folder, "sec.properties").exists());

		// prompt: the file asks for it each time
		console.isInteractive = true;
		res = run("connect -save /smem sec", "prompt\n");
		assertEquals(0, res.exitCode, res.getStdErr());
		Properties saved = load(new File(folder, "sec.properties"));
		assertEquals("@prompt:", saved.getProperty("password"));
		assertEquals("h1", saved.getProperty("host"));
		assertFalse(Files.readString(new File(folder, "sec.properties").toPath()).contains("hunter2"));
		assertTrue(keychain.secrets.isEmpty());

		// ref: the secret goes in the keychain and the file holds the reference
		res = run("connect -save /smem sec2", "ref\n");
		assertEquals(0, res.exitCode, res.getStdErr());
		saved = load(new File(folder, "sec2.properties"));
		assertEquals("@keychain:parley/secretmem/tester@h1", saved.getProperty("password"));
		assertEquals("hunter2", keychain.secrets.get("parley/secretmem/tester@h1"));
		assertFalse(Files.readString(new File(folder, "sec2.properties").toPath()).contains("hunter2"));

		// an answer that is neither is asked again, and the end of the input saves nothing
		res = run("connect -save /smem sec3", "maybe\n");
		assertEquals(1, res.exitCode);
		assertFalse(new File(folder, "sec3.properties").exists());
	}

	@Test
	public void aKeychainEntryIsReplacedOnlyWhenAsked() throws IOException {
		console.isInteractive = true;
		assertEquals(0, run("connect secretmem password=hunter2 user=tester host=h1 /smem", "").exitCode);
		assertEquals(0, run("connect -save /smem one", "ref\n").exitCode);
		assertEquals(0, run("connect -save /smem same", "ref\n").exitCode, "the same secret asks nothing");
		assertEquals(0, run("disconnect /smem", "").exitCode);

		assertEquals(0, run("connect secretmem password=other user=tester host=h1 /smem", "").exitCode);
		ExecuteResult res = run("connect -save /smem two", "ref\nn\n");
		assertEquals(1, res.exitCode);
		assertFalse(new File(folder, "two.properties").exists());
		assertEquals("hunter2", keychain.secrets.get("parley/secretmem/tester@h1"), "left as it was");

		res = run("connect -save /smem two", "ref\ny\n");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("other", keychain.secrets.get("parley/secretmem/tester@h1"));
	}

	@Test
	public void aReferenceIsSavedAsItIs() throws IOException {
		assertEquals(0, run("connect secretmem password=@env:NO_SUCH_VARIABLE_FOR_FSH_TEST /smem", "").exitCode);
		ExecuteResult res = run("connect -save /smem refd", "");
		assertEquals(0, res.exitCode, res.getStdErr());
		assertEquals("@env:NO_SUCH_VARIABLE_FOR_FSH_TEST", load(new File(folder, "refd.properties")).getProperty("password"));
	}

	@Test
	public void noKeychainRefusesRef() throws IOException {
		Credentials.unregister("keychain");
		try {
			assertEquals(0, run("connect secretmem password=hunter2 /smem", "").exitCode);
			console.isInteractive = true;
			ExecuteResult res = run("connect -save /smem nokc", "ref\n");
			assertEquals(1, res.exitCode);
			assertTrue(res.getStdErr().contains("no keychain"), res.getStdErr());
			assertFalse(new File(folder, "nokc.properties").exists());
		} finally {
			Credentials.register(keychain);
		}
	}

	@Test
	public void folderCanBeMoved() throws IOException {
		File moved = new File(other, "moved-folder");
		String was = System.getProperty(SavedConnections.FOLDER_PROPERTY);
		System.setProperty(SavedConnections.FOLDER_PROPERTY, moved.getAbsolutePath());
		try {
			assertEquals(0, run("connect memory /smem", "").exitCode);
			ExecuteResult res = run("connect -save /smem there", "");
			assertEquals(0, res.exitCode, res.getStdErr());
			assertTrue(new File(moved, "there.properties").isFile(), "the folder is made");
			assertEquals(0, folder.listFiles().length);
			assertEquals("there -> memory /smem", run("connect -save", "").getStdOut().trim());
		} finally {
			System.setProperty(SavedConnections.FOLDER_PROPERTY, was);
		}
	}

	@Test
	public void aFileOfTheWrongKindIsReported() throws IOException {
		Files.writeString(new File(folder, "broken.properties").toPath(), "host=x\n");
		ExecuteResult res = run("connect -save", "");
		assertEquals(1, res.exitCode);
		assertTrue(res.getStdErr().contains("broken"), res.getStdErr());
		assertNotNull(res.getStdOut());
	}
}
