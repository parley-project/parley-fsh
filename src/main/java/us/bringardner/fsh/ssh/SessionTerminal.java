package us.bringardner.fsh.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import us.bringardner.parley.term.tty.Terminal;

/**
 * A full-screen program's terminal on a session's streams (an ssh channel, a web socket): the
 * keys come from the session's input, the screen goes to its output, and the size is what the
 * client last said ({@link #setSize}). While the screen is up, Ctrl-C and Ctrl-Z are the
 * program's keys ({@link #isScreenUp}), not signals for the shell.
 *
 * @author Tony Bringardner
 */
public class SessionTerminal implements Terminal {

	private static final int POLL_MS = 5;

	private final InputStream in;
	private final OutputStream out;
	private volatile int columns = 80;
	private volatile int rows = 24;
	private volatile boolean screenUp;

	public SessionTerminal(InputStream in, OutputStream out) {
		this.in = in;
		this.out = out;
	}

	/** The client's window changed. */
	public void setSize(int columns, int rows) {
		if( columns > 0 && rows > 0 ) {
			this.columns = columns;
			this.rows = rows;
		}
	}

	/** True between startScreen and endScreen. */
	public boolean isScreenUp() {
		return screenUp;
	}

	@Override
	public int read(int timeoutMs) throws IOException {
		if( timeoutMs < 0 ) {
			return in.read();
		}
		long end = System.currentTimeMillis() + timeoutMs;
		while( true ) {
			if( in.available() > 0 ) {
				return in.read();
			}
			if( System.currentTimeMillis() >= end ) {
				return -2;
			}
			try {
				Thread.sleep(POLL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new InterruptedIOException();
			}
		}
	}

	@Override
	public void write(String text) throws IOException {
		out.write(text.getBytes(StandardCharsets.UTF_8));
	}

	@Override
	public void flush() throws IOException {
		out.flush();
	}

	@Override
	public int[] size() {
		return new int[] { columns, rows };
	}

	@Override
	public void startScreen() {
		screenUp = true;
	}

	@Override
	public void endScreen() {
		screenUp = false;
	}

	@Override
	public int lend(ProcessBuilder program) throws IOException {
		throw new IOException("can't run a program on this terminal");
	}
}
