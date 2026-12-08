package us.bringardner.fsh.spi;

import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import us.bringardner.fsh.NativeKeyboard;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.term.screen.Screen;
import us.bringardner.parley.term.screen.Tui;
import us.bringardner.parley.term.tty.Key;
import us.bringardner.parley.term.tty.NativeTerminal;
import us.bringardner.parley.term.tty.Terminal;

/**
 * A full-screen program that asks for its keys one at a time (an editor), on a {@link Terminal}:
 * parley-term's {@link Tui} reads the keys and draws, and the program runs on a thread of its own
 * and blocks in {@link #nextKey()}, as it would reading a keyboard.
 * <p>
 * Whatever the program has drawn into its state is shown by the renderer, which runs only while the
 * program waits for a key, so the two never see the state at once. A change of the terminal's size
 * is drawn again at the next key.
 * <p>
 * Editor plugins use {@link #terminalFor} to get the terminal to run on: the session's own (the web)
 * or the shell's.
 *
 * @author Tony Bringardner
 */
public final class FullScreen {

	/** What the program does: ask {@link FullScreen#nextKey()} until it is done. */
	public interface Body {
		void run(FullScreen screen) throws IOException;
	}

	private static final Key END = Key.of(Key.Code.ESC);

	private final Terminal terminal;
	private final ReentrantLock lock = new ReentrantLock();
	private final LinkedBlockingQueue<Key> keys = new LinkedBlockingQueue<>();
	private final Tui tui;
	private volatile Consumer<Screen> renderer = s -> {
	};
	private volatile boolean over;
	private volatile boolean inputEnded;

	private FullScreen(Terminal terminal) {
		this.terminal = terminal;
		this.tui = new Tui(terminal);
	}

	/**
	 * The terminal an editor runs on: the one the request brought (a session's own), else the shell's
	 * terminal.
	 */
	public static Terminal terminalFor(ShellContext ctx, Terminal requested) throws IOException {
		if( requested != null ) {
			return requested;
		}
		ctx.stdout.flush();
		ctx.stderr.flush();
		return new NativeTerminal(false);
	}

	/** True when something can be shown full screen here (a session terminal, or fsh's own terminal). */
	public static boolean available(ShellContext ctx, Terminal requested) {
		return requested != null ? ctx.stdout == ctx.console.getStdOut() : NativeKeyboard.isAvailible() && NativeKeyboard.terminal() && ctx.stdout == System.out;
	}

	/**
	 * Run body on the terminal until it returns or the keys end. The screen is put back as it was.
	 */
	public static void run(Terminal terminal, Body body) throws IOException {
		new FullScreen(terminal).go(body);
	}

	/** What draws the program's state; set before the first {@link #nextKey()}. */
	public void setRenderer(Consumer<Screen> renderer) {
		this.renderer = renderer;
	}

	/** {columns, rows} now */
	public int[] size() throws IOException {
		return terminal.size();
	}

	/**
	 * Show the state, then wait for the next key. null: the keys ended (the terminal is gone).
	 */
	public Key nextKey() throws IOException {
		if( inputEnded ) {
			return null;
		}
		// draw what the program holds now, and let the screen read while it waits
		tui.ui.execute(() -> {
		});
		lock.unlock();
		Key k;
		try {
			k = keys.take();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new java.io.InterruptedIOException();
		} finally {
			lock.lock();
		}
		if( k == END ) {
			inputEnded = true;
			return null;
		}
		return k;
	}

	private void go(Body body) throws IOException {
		IOException[] failed = {null};
		RuntimeException[] crashed = {null};
		Thread worker = new Thread(() -> {
			lock.lock();
			try {
				body.run(this);
			} catch (IOException e) {
				failed[0] = e;
			} catch (RuntimeException e) {
				crashed[0] = e;
			} finally {
				over = true;
				lock.unlock();
			}
		}, "full-screen");
		worker.setDaemon(true);
		try {
			worker.start();
			tui.run(new Tui.App() {
				@Override
				public void render(Screen screen) {
					// (while the program works, the frame waits: it is drawn at its next wait for a key)
					lock.lock();
					try {
						if( !over ) {
							renderer.accept(screen);
						}
					} finally {
						lock.unlock();
					}
				}

				@Override
				public boolean key(Key key) {
					keys.add(key);
					return false;
				}

				@Override
				public boolean isDone() {
					return over;
				}
			});
		} finally {
			// the keys ended (or the screen failed) while the program waited: it learns it is over
			keys.add(END);
			try {
				worker.join(5000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		if( failed[0] != null ) {
			throw failed[0];
		}
		if( crashed[0] != null ) {
			throw crashed[0];
		}
	}
}
