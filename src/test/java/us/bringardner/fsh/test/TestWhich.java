package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;

/**
 * which says what fsh will run (a program's path, or the name of a builtin), found by the code the executor uses (Programs, and type's order), on the
 * memory file system, whose files keep permissions.
 */
public class TestWhich {

	/** {stdout, stderr, status} of code, run in a shell of its own with a memory file system at /mem */
	private static String[] run(String code) {
		Console c = new Console();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		c.setStdOut(new PrintStream(out));
		c.setStdErr(new PrintStream(err));
		c.setStdIn(new ByteArrayInputStream(new byte[0]));
		int status = c.executeScript("shopt -s fshutils; connect memory /mem >/dev/null; "+code);
		return new String[] {out.toString().replace("\r", ""), err.toString(), ""+status};
	}

	private static final String TWO_DIRS = "mkdir /mem/b1 /mem/b2; echo 'echo ran-b1' > /mem/b1/prog; echo 'echo ran-b2' > /mem/b2/prog; ";

	@Test
	public void aBuiltinHasNoPathAndIsItsName() {
		String[] r = run("which cd; echo rc=$?");
		assertEquals("", r[1]);
		assertEquals("cd\nrc=0\n", r[0]);
	}

	@Test
	public void anAliasAFunctionAndAKeywordAreTheirNames() {
		String[] r = run("alias ll='ls -l'; f() { :; }; which ll f if");
		assertEquals("", r[1]);
		assertEquals("ll\nf\nif\n", r[0]);
	}

	@Test
	public void whatItSaysIsWhatRunsWhenItIsUsedAsACommand() {
		// a builtin: its name, so cmd runs the builtin (and a program: its path, on a connected file system too)
		String[] r = run(TWO_DIRS+"chmod 644 /mem/b1/prog; chmod +x /mem/b2/prog; PATH=/mem/b1:/mem/b2; cmd=$(which cd); $cmd /mem/b1; pwd; cmd=$(which prog); $cmd");
		assertEquals("", r[1]);
		assertEquals("/mem/b1\nran-b2\n", r[0]);
	}

	@Test
	public void allIncludesTheBuiltinAndThePrograms() {
		String[] r = run(TWO_DIRS+"chmod +x /mem/b1/prog /mem/b2/prog; PATH=/mem/b1:/mem/b2; which -a cd prog");
		assertEquals("", r[1]);
		assertEquals("cd\n/mem/b1/prog\n/mem/b2/prog\n", r[0]);
	}

	@Test
	public void aProgramIsItsPathFromPATHAsWritten() {
		String[] r = run(TWO_DIRS+"chmod +x /mem/b1/prog /mem/b2/prog; PATH=/mem/b1:/mem/b2/; which prog; which -a prog; echo rc=$?");
		assertEquals("", r[1]);
		assertEquals("/mem/b1/prog\n/mem/b1/prog\n/mem/b2/prog\nrc=0\n", r[0]);
	}

	@Test
	public void aFileThatCannotRunIsPassedOverAsTheExecutorDoes() {
		// b1's prog can't run: the executor runs b2's, so which says b2's
		String[] r = run(TWO_DIRS+"chmod 644 /mem/b1/prog; chmod +x /mem/b2/prog; PATH=/mem/b1:/mem/b2; which prog; prog");
		assertEquals("", r[1]);
		assertEquals("/mem/b2/prog\nran-b2\n", r[0]);
	}

	@Test
	public void theTableOfProgramsFoundBeforeIsWhatRuns() {
		// hash -p: the shell runs b2's prog although b1's is first on the PATH, and so which says
		String[] r = run(TWO_DIRS+"chmod +x /mem/b1/prog /mem/b2/prog; PATH=/mem/b1:/mem/b2; hash -p /mem/b2/prog prog; which prog; prog");
		assertEquals("", r[1]);
		assertEquals("/mem/b2/prog\nran-b2\n", r[0]);
	}

	@Test
	public void aFileOfTheCurrentDirectoryIsSaidWhenNothingIsOnPATH() {
		// (fsh runs a file of the current directory without ./, bash does not)
		String[] r = run("cd /mem; echo 'echo here' > tool; chmod +x tool; PATH=/mem/nowhere; which tool; tool");
		assertEquals("", r[1]);
		assertEquals("./tool\nhere\n", r[0]);
	}

	@Test
	public void whichAndTypeFindTheSameFile() {
		String[] r = run(TWO_DIRS+"chmod 644 /mem/b1/prog; chmod +x /mem/b2/prog; PATH=/mem/b1:/mem/b2; which prog; type -p prog");
		assertEquals("", r[1]);
		assertEquals("/mem/b2/prog\n/mem/b2/prog\n", r[0]);
	}

	@Test
	public void aNameThatIsNotFoundSaysNothingAndFails() {
		String[] r = run("which nosuchcommand-xyz; echo rc=$?");
		assertEquals("", r[1]);
		assertEquals("rc=1\n", r[0]);
		// (one that is found does not make up for one that is not)
		assertEquals("1", run("which cd nosuchcommand-xyz > /dev/null")[2]);
	}
}
