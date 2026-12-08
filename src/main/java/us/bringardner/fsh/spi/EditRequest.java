package us.bringardner.fsh.spi;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.term.tty.Terminal;

/** What edit asks an {@link EditorProvider} to edit. */
public class EditRequest {

	/** the file as the shell resolved it, on whatever file system it is: it may not exist yet */
	public final FileSource file;
	/** the name as it was typed, for messages */
	public final String name;

	/** the terminal to run on when the session has one of its own (a remote or web session), else null: the shell's */
	public final Terminal terminal;

	public EditRequest(FileSource file, String name) {
		this(file, name, null);
	}

	public EditRequest(FileSource file, String name, Terminal terminal) {
		this.file = file;
		this.name = name;
		this.terminal = terminal;
	}
}
