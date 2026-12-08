package us.bringardner.fsh;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;

public interface KeyboardReader {

	public static final KeyboardReader reader=new KeyboardReader() {
		KeyboardReader localReader;
		
		@Override
		public void setPrompt(String prompt) {
			localReader.setPrompt(prompt);			
		}
		
		@Override
		public String readLine(Console console) throws IOException {
			return localReader.readLine(console);
		}


		@Override
		public PrintStream getStdErr() {
			return localReader.getStdErr();
		}

		@Override
		public PrintStream getStdOut() {
			return localReader.getStdOut();
		}

		@Override
		public InputStream getStdIn() {
			return localReader.getStdIn();
		}

		@Override
		public void setEditLineText(String text) {
			localReader.setEditLineText(text);
			
		}
	};
	
	public static KeyboardReader getKeyboadReader() {
		
		return null;
	}
	
	/**
	 * @return the line typed, without the line terminator, or null at the end of input
	 */
	public  String readLine(Console console) throws IOException;	
	public void setPrompt(String prompt);
	public void setEditLineText(String text);
	public PrintStream getStdErr();

	public PrintStream getStdOut();

	public InputStream getStdIn();

	/**
	 * The terminal full-screen commands (browse, view, an editor) run on, for a keyboard that is
	 * not fsh's own terminal: a remote session, a web page. null: the shell's own terminal, if it has one.
	 */
	default us.bringardner.parley.term.tty.Terminal getTerminal() {
		return null;
	}
	

}
