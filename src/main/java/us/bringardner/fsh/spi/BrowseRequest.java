package us.bringardner.fsh.spi;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.term.tty.Terminal;

/** What browse asks a {@link BrowserProvider} to show. */
public final class BrowseRequest {

	/** the folder on the left (or the only one) */
	public final FileSource left;
	/** the folder on the right */
	public final FileSource right;
	/** start with one pane (browse -1) */
	public final boolean onePane;
	/** the shell's connections: a file system connected in the browser is connected here (null: none) */
	public final ShellConnections connections;

	public BrowseRequest(FileSource left, FileSource right, boolean onePane) {
		this(left, right, onePane, null);
	}

	/** the terminal to run on when the session has one of its own (a remote or web session), else null: the shell's */
	public final Terminal terminal;

	public BrowseRequest(FileSource left, FileSource right, boolean onePane, ShellConnections connections) {
		this(left, right, onePane, connections, null);
	}

	public BrowseRequest(FileSource left, FileSource right, boolean onePane, ShellConnections connections, Terminal terminal) {
		this.left = left;
		this.right = right;
		this.onePane = onePane;
		this.connections = connections;
		this.terminal = terminal;
	}
}
