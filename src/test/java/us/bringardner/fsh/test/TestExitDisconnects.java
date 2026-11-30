package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.parley.files.FileSourceFactory;

/** When the shell ends (exit), the file systems it connected are disconnected, not left open. */
public class TestExitDisconnects extends AbstractConsoleTest {

	@BeforeAll
	public static void beforeAll() throws IOException {
		setup("ConnectTestFiles");
	}

	@Test
	public void exitDisconnectsTheConnections() throws Exception {
		boolean exitJvm = Console.exitJvm;
		// (Console.exit would end the test's JVM)
		Console.exitJvm = false;
		FileSourceFactory factory = null;
		try {
			ExecuteResult res = executeCommand("connect memory /exitmem", "");
			assertEquals(0, res.exitCode, "connect: "+res.getStdErr());
			assertNotNull(console.connections().get("/exitmem"));
			factory = console.connections().get("/exitmem").getFileSourceFactory();
			assertTrue(factory.isConnected());

			Console.exit(console, 0);

			assertFalse(factory.isConnected(), "the connection is closed when the shell exits");
			assertFalse(console.connections().containsKey("/exitmem"));
		} finally {
			Console.exitJvm = exitJvm;
			if( factory != null && factory.isConnected()) {
				// (the test failed before exit closed it)
				factory.disConnect();
			}
		}
	}

	@Test
	public void disconnectAllWithNothingConnectedDoesNothing() {
		assertDoesNotThrow(() -> console.disconnectAll(1000));
	}
}
