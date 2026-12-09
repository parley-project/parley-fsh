package us.bringardner.fsh.ssh;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.KeyboardReader;
import us.bringardner.fsh.Completion;
import us.bringardner.fsh.exec.PipeInput;
import us.bringardner.parley.term.line.LineEditor;

/**
 * fsh's keyboard over an SSH session channel.
 * <p>
 * With a pseudo terminal (ssh -t, an interactive login) the client sends raw keys and shows
 * only what comes back, so this does what a terminal's line discipline would: echo,
 * backspace, Ctrl-U (erase the line), Ctrl-C (drop the line), Ctrl-D (end of input on an
 * empty line), Enter, escape sequences ignored, and "\n" written as "\r\n". Without one
 * (ssh host &lt; script) the input is read as lines, with no echo.
 *
 * @author Tony Bringardner
 */
public class SshTerminal implements KeyboardReader {

	private static final int CTRL_C = 3;
	private static final int CTRL_D = 4;
	private static final int BS = 8;
	private static final int CTRL_U = 0x15;
	private static final int ESC = 0x1b;
	private static final int DEL = 0x7f;

	private final InputStream in;
	private final PrintStream out;
	private final PrintStream err;
	private final boolean pty;
	private final SessionTerminal screen;
	private volatile String prompt = "";
	private volatile String editText;
	// A CR ended the last line: a LF right after it belongs to it
	private boolean afterCr;

	/**
	 * @param in the channel's input (the client's keys)
	 * @param out the channel's output
	 * @param err the channel's stderr
	 * @param pty true if the client asked for a pseudo terminal
	 */
	public SshTerminal(InputStream in, OutputStream out, OutputStream err, boolean pty) {
		this.in = in;
		this.pty = pty;
		this.out = new PrintStream(pty ? new CrLf(out) : out, true, StandardCharsets.UTF_8);
		this.err = new PrintStream(pty ? new CrLf(err) : err, true, StandardCharsets.UTF_8);
		// (a full-screen program writes its own cursor moves: no \n to \r\n)
		this.screen = pty ? new SessionTerminal(in, out) : null;
	}

	/** with a pseudo terminal, the terminal browse, view and editors run on */
	@Override
	public us.bringardner.parley.term.tty.Terminal getTerminal() {
		return screen;
	}

	/** the session's terminal, or null without a pseudo terminal */
	public SessionTerminal getSessionTerminal() {
		return screen;
	}

	@Override
	public String readLine(Console console) throws IOException {
		if( pty && editText == null && in instanceof PipeInput ) {
			return readWithEditor(console);
		}
		out.print(prompt);
		out.flush();
		return pty ? readEdited() : readPlain();
	}

	/**
	 * A line edited as readline does (arrows, Home and End, Ctrl-A and Ctrl-E, Ctrl-R history search,
	 * the history keys, completion, set -o vi), as at a terminal. (The editor needs to know whether more
	 * of a key sequence is waiting: that is what the shell's PipeInput can say.)
	 */
	private String readWithEditor(Console console) throws IOException {
		LineEditor.Keys keys = new LineEditor.Keys() {
			@Override
			public int next() throws IOException {
				int b = in.read();
				return b < 0 ? LineEditor.KEY_EOF : b;
			}

			@Override
			public int nextWithin(long millis) throws IOException {
				long until = System.currentTimeMillis() + millis;
				while( in.available() <= 0 && System.currentTimeMillis() < until ) {
					try {
						Thread.sleep(2);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						break;
					}
				}
				return in.available() > 0 ? next() : LineEditor.KEY_NONE;
			}
		};
		java.util.List<String> history = new java.util.ArrayList<>();
		for(Console.HistoryEntry e : console.history) {
			history.add(e.command);
		}
		LineEditor editor = new LineEditor(keys, out, history);
		editor.setColumns(screen.size()[0]);
		editor.setCompleter(new Completion(console));
		editor.setViMode(console.isOptionEnabled(Console.Option.Vi));
		LineEditor.setCommandRunner(console::runBindCommand);
		return editor.readLine(prompt);
	}

	/** with a pseudo terminal: ask a question of the command that runs, the answer typed with the terminal's echo and backspace */
	public boolean canAsk() {
		return pty;
	}

	/** a line typed as the answer to a command's question (see {@link #canAsk()}) */
	public String ask(String question) throws IOException {
		out.print(question);
		out.flush();
		return readEdited();
	}

	/** a secret typed as the answer to a command's question: each character shows as * (see {@link #canAsk()}) */
	public String askSecret(String question) throws IOException {
		out.print(question);
		out.flush();
		masked = true;
		try {
			return readEdited();
		} finally {
			masked = false;
		}
	}

	/** a line typed with no echo at all, as bash's read -s (see {@link #canAsk()}) */
	public String askSilent(String question) throws IOException {
		out.print(question);
		out.flush();
		masked = true;
		silent = true;
		try {
			return readEdited();
		} finally {
			masked = false;
			silent = false;
		}
	}

	/**
	 * A line typed as read's answer: as {@link #ask} (or with no echo at all, {@code silent}), but with read's own
	 * ways to end: after TIMEOUT_MS of waiting (the text typed so far is returned, see {@link #timedOut()}), after
	 * MAX characters (Enter ends it earlier unless EXACT, which takes Enter as a character too), or at DELIMITER
	 * (an ASCII character other than the line end, which is then an ordinary character); none of these: 0, 0, -1.
	 */
	public String askFor(String question, boolean silent, long timeoutMs, int max, boolean exact, int delimiter) throws IOException {
		out.print(question);
		out.flush();
		this.silent = silent;
		this.masked = silent;
		this.deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : -1;
		this.timedOut = false;
		this.maxChars = max;
		this.exactChars = exact;
		this.delimiter = delimiter;
		try {
			return readEdited();
		} finally {
			masked = false;
			this.silent = false;
			deadline = -1;
			maxChars = 0;
			exactChars = false;
			delimiter = -1;
		}
	}

	/** true when the last {@link #askFor} ended because the time ran out */
	public boolean timedOut() {
		return timedOut;
	}

	private long deadline = -1;
	private volatile boolean timedOut;
	private int maxChars;
	private boolean exactChars;
	private int delimiter = -1;

	/** false when the time ran out before a key came */
	private boolean waitForKey() throws IOException {
		if( deadline < 0 ) {
			return true;
		}
		while( in instanceof us.bringardner.fsh.SharedInput ? !((us.bringardner.fsh.SharedInput) in).readyOrEnded() : in.available() <= 0 ) {
			if( System.currentTimeMillis() >= deadline ) {
				return false;
			}
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return true;
	}

	/** reading a secret: the echo is a * for each character */
	private boolean masked;
	/** reading with no echo at all: not even a * (erasing shows nothing either) */
	private boolean silent;

	private String readPlain() throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int b;
		while( (b = in.read()) >= 0 ) {
			if( b == '\n' ) {
				return text(line);
			}
			if( b != '\r' ) {
				line.write(b);
			}
		}
		return line.size() == 0 ? null : text(line);
	}

	private String readEdited() throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		String pre = editText;
		editText = null;
		if( pre != null ) {
			byte[] p = pre.getBytes(StandardCharsets.UTF_8);
			line.write(p, 0, p.length);
			out.print(pre);
			out.flush();
		}
		while( true ) {
			if( !waitForKey() ) {
				timedOut = true;
				return text(line);
			}
			int b = in.read();
			if( b < 0 ) {
				return line.size() == 0 ? null : text(line);
			}
			if( afterCr && b == '\n' ) {
				afterCr = false;
				continue;
			}
			afterCr = false;
			switch (b) {
			case '\r':
				afterCr = true;
				// fall through
			case '\n':
				if( !silent ) {
					out.print("\n");
					out.flush();
				}
				if( exactChars || delimiter >= 0 ) {
					// (read -N and read -d take Enter as a character of the answer)
					line.write('\n');
					if( maxChars > 0 && count(line) >= maxChars ) {
						return text(line);
					}
					break;
				}
				return text(line);
			case DEL:
			case BS:
				if( erase(line) && !silent ) {
					out.print("\b \b");
					out.flush();
				}
				break;
			case CTRL_U:
				while( erase(line) ) {
					if( !silent ) {
						out.print("\b \b");
					}
				}
				out.flush();
				break;
			case CTRL_C:
				out.print("^C\n");
				out.flush();
				return "";
			case CTRL_D:
				if( line.size() == 0 ) {
					out.print("\n");
					out.flush();
					return null;
				}
				break;
			case ESC:
				skipEscape();
				break;
			default:
				if( b >= 0x20 || b >= 0x80 ) {
					if( delimiter >= 0 && b == delimiter ) {
						if( !silent ) {
							out.write(b);
							out.flush();
						}
						return text(line);
					}
					line.write(b);
					if( !masked ) {
						out.write(b);
						out.flush();
					} else if( !silent && (b & 0xc0) != 0x80 ) {
						out.write('*');
						out.flush();
					}
					if( maxChars > 0 && b < 0x80 && count(line) >= maxChars ) {
						// (an ASCII character is complete: a longer one ends when its last byte came, below)
						return text(line);
					}
				}
			}
		}
	}

	private static int count(ByteArrayOutputStream line) {
		String t = text(line);
		return t.codePointCount(0, t.length());
	}

	/**
	 * Remove the last character (all the bytes of a UTF-8 character).
	 */
	private static boolean erase(ByteArrayOutputStream line) {
		byte[] b = line.toByteArray();
		if( b.length == 0 ) {
			return false;
		}
		int n = b.length-1;
		while( n > 0 && (b[n] & 0xc0) == 0x80 ) {
			n--;
		}
		line.reset();
		line.write(b, 0, n);
		return true;
	}

	/**
	 * Arrow keys and the like (ESC [ ... final byte) are dropped.
	 */
	private void skipEscape() throws IOException {
		int b = in.read();
		if( b == '[' || b == 'O' ) {
			do {
				b = in.read();
			} while( b >= 0 && (b < 0x40 || b > 0x7e) );
		}
	}

	private static String text(ByteArrayOutputStream b) {
		return new String(b.toByteArray(), StandardCharsets.UTF_8);
	}

	@Override
	public void setPrompt(String prompt) {
		this.prompt = prompt == null ? "" : prompt;
	}

	@Override
	public void setEditLineText(String text) {
		this.editText = text;
	}

	@Override
	public PrintStream getStdErr() {
		return err;
	}

	@Override
	public PrintStream getStdOut() {
		return out;
	}

	@Override
	public InputStream getStdIn() {
		return in;
	}

	/**
	 * "\n" to "\r\n", as a terminal's output processing (ONLCR) does.
	 */
	private static final class CrLf extends FilterOutputStream {
		private int last;

		CrLf(OutputStream out) {
			super(out);
		}

		@Override
		public void write(int b) throws IOException {
			if( b == '\n' && last != '\r' ) {
				out.write('\r');
			}
			out.write(b);
			last = b;
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			ByteArrayOutputStream tmp = new ByteArrayOutputStream(len+16);
			for (int i = off; i < off+len; i++) {
				if( b[i] == '\n' && last != '\r' ) {
					tmp.write('\r');
				}
				tmp.write(b[i]);
				last = b[i];
			}
			out.write(tmp.toByteArray());
		}
	}
}
