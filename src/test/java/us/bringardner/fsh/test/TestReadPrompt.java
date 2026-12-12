package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.InteractiveInput;

/**
 * read -p shows its prompt (on standard error) only when the input is a person typing, as bash does for a
 * terminal: typed input (the console of the IDE) is one, a file or a pipe is not.
 */
public class TestReadPrompt {

	/** input fed by a person typing, as the IDE's console is */
	private static class Typed extends ByteArrayInputStream implements InteractiveInput {
		Typed(String text) {
			super(text.getBytes(StandardCharsets.UTF_8));
		}
	}

	/** what the script wrote to standard output and standard error, joined by | */
	private static String run(InputStream in, String code) {
		Console c = new Console();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(in);
		c.executeScript(code);
		return out.toString().replace("\r", "")+"|"+err.toString().replace("\r", "");
	}

	@Test
	public void typedInputShowsThePrompt() {
		assertEquals("got y\n|Continue? ", run(new Typed("y\n"), "read -p 'Continue? ' a; echo got $a"));
	}

	@Test
	public void inputThatIsNotTypedShowsNoPrompt() {
		assertEquals("got y\n|", run(new ByteArrayInputStream("y\n".getBytes(StandardCharsets.UTF_8)), "read -p 'Continue? ' a; echo got $a"));
	}
}
