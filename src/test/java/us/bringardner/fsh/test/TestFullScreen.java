package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.spi.FullScreen;
import us.bringardner.fsh.ssh.SessionTerminal;
import us.bringardner.parley.term.screen.Style;
import us.bringardner.parley.term.tty.Key;

/** A program that asks for keys one at a time, on a terminal made of streams. */
public class TestFullScreen {

	/** keys typed by the test; ends when closed */
	private static final class Typed extends InputStream {
		private final LinkedBlockingQueue<Integer> bytes = new LinkedBlockingQueue<>();
		private int next = -2;

		void type(String s) {
			for(byte b : s.getBytes(StandardCharsets.UTF_8)) {
				bytes.add(b & 0xff);
			}
		}

		@Override
		public void close() {
			bytes.add(-1);
		}

		@Override
		public int available() {
			return next != -2 || !bytes.isEmpty() ? 1 : 0;
		}

		@Override
		public int read() throws IOException {
			if( next != -2 ) {
				int r = next;
				next = -2;
				return r;
			}
			try {
				return bytes.take();
			} catch (InterruptedException e) {
				throw new java.io.InterruptedIOException();
			}
		}
	}

	private static String shown(ByteArrayOutputStream out) {
		synchronized (out) {
			return out.toString(StandardCharsets.UTF_8);
		}
	}

	private static void waitFor(ByteArrayOutputStream out, String text) throws InterruptedException {
		long end = System.currentTimeMillis()+5000;
		while( !shown(out).contains(text) && System.currentTimeMillis() < end ) {
			Thread.sleep(10);
		}
		assertTrue(shown(out).contains(text), text+" in "+shown(out).replace("\u001b", "ESC"));
	}

	@Test
	public void theProgramAsksForKeysAndTheScreenShowsItsState() throws Exception {
		Typed in = new Typed();
		ByteArrayOutputStream out = new ByteArrayOutputStream() {
			@Override
			public synchronized void write(byte[] b, int off, int len) {
				super.write(b, off, len);
			}
		};
		SessionTerminal terminal = new SessionTerminal(in, out);
		terminal.setSize(40, 5);
		List<String> typed = new ArrayList<>();
		StringBuilder state = new StringBuilder();
		Thread t = new Thread(() -> {
			try {
				FullScreen.run(terminal, fs -> {
					fs.setRenderer(screen -> screen.text(0, 0, "typed:"+state, Style.NORMAL, screen.width()));
					for(Key k = fs.nextKey(); k != null && !k.isChar('q'); k = fs.nextKey()) {
						typed.add(k.toString());
						state.append((char)k.ch);
					}
				});
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
		t.start();
		in.type("ab");
		// (the screen is drawn as changes, so a and b may come in two pieces)
		long end = System.currentTimeMillis()+5000;
		while( !shown(out).replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "").matches("(?s).*typed:.*a.*b.*") && System.currentTimeMillis() < end ) {
			Thread.sleep(10);
		}
		assertTrue(shown(out).replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "").matches("(?s).*typed:.*a.*b.*"), shown(out).replace("\u001b", "ESC"));
		assertTrue(shown(out).contains("\u001b[?1049h"), "the alternate screen came up");
		in.type("q");
		t.join(5000);
		assertTrue(!t.isAlive());
		assertEquals(List.of("a", "b"), typed);
		assertTrue(shown(out).contains("\u001b[?1049l"), "the screen went away");
		assertTrue(!terminal.isScreenUp());
		in.close();
	}

	@Test
	public void theProgramSeesTheEndOfTheKeys() throws Exception {
		Typed in = new Typed();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		SessionTerminal terminal = new SessionTerminal(in, out);
		Object[] last = {"not asked"};
		Thread t = new Thread(() -> {
			try {
				FullScreen.run(terminal, fs -> {
					last[0] = fs.nextKey();
				});
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
		t.start();
		Thread.sleep(200);
		in.close();
		t.join(5000);
		assertTrue(!t.isAlive());
		assertNull(last[0]);
	}
}
