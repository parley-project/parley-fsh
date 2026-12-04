/**
 *	Copyright 2026 Tony Bringardner
 *
 *	Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License.
 *	You may obtain a copy of the License at
 *
 *	http://www.apache.org/licenses/LICENSE-2.0
 *
 *	Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *	on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for
 *	the specific language governing permissions and limitations under the License.
 */
package us.bringardner.fsh.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import us.bringardner.fsh.Console;
import us.bringardner.fsh.DebugContext;
import us.bringardner.fsh.ShellContext;
import us.bringardner.fsh.ShellContext.FrameVariables;
import us.bringardner.fsh.syntax.Ast;

/**
 * What a debugger sees of each frame of the call stack (ShellContext.getFrameVariables and
 * getGlobalVariables): a function call's own locals and arguments, kept apart from its callers'.
 */
public class TestFrameVariables {

	/** What was looked at where the script ran `echo mark`. */
	private static final class Look {
		List<FrameVariables> frames;
		Map<String,Object> globals;
		Map<String,Object> flat;
		List<String[]> callFrames;
	}

	private static Look look(String script) throws Exception {
		Look ret = new Look();
		Console c = new Console();
		c.setDebugContext(new DebugContext() {
			@Override
			public synchronized void before(Ast.Node node, String source, ShellContext ctx) {
				if( node.text(source).trim().equals("echo mark") && ret.frames == null ) {
					ret.frames = ctx.getFrameVariables();
					ret.globals = ctx.getGlobalVariables();
					ret.flat = ctx.getVariables();
					ret.callFrames = new ArrayList<>(ctx.callFrames);
				}
			}
		});
		c.executeScript(script);
		assertTrue(ret.frames != null, "echo mark was not reached");
		return ret;
	}

	@Test
	public void eachCallKeepsItsOwnLocals() throws Exception {
		Look look = look("n=global\nf() {\n  local n=outer\n  g one two\n}\ng() {\n  local n=inner\n  echo mark\n}\nf\n");
		// one for each call frame, outermost first: f, g
		assertEquals(2, look.frames.size());
		assertEquals(2, look.callFrames.size());
		assertEquals("outer", look.frames.get(0).locals.get("n"));
		assertEquals("inner", look.frames.get(1).locals.get("n"));
		assertEquals(List.of(), look.frames.get(0).arguments);
		assertEquals(List.of("one", "two"), look.frames.get(1).arguments);
		assertTrue(look.frames.get(0).function);
		// (the merged view has the innermost n only)
		assertEquals("inner", look.flat.get("n"));
		// outside the functions n is the script's
		assertEquals("global", look.globals.get("n"));
	}

	@Test
	public void theGlobalsLeaveOutTheFunctionsAndItsArguments() throws Exception {
		Look look = look("x=1\nf() {\n  local y=2\n  echo mark\n}\nf a b\n");
		assertEquals("1", String.valueOf(look.globals.get("x")));
		assertFalse(look.globals.containsKey("y"), "y is f's");
		assertFalse(look.globals.containsKey("$1"), "$1 is f's");
		assertEquals("2", String.valueOf(look.flat.get("y")));
		assertEquals("a", look.flat.get("$1"));
	}

	@Test
	public void aSourcedFileIsAFrameWithoutVariables() throws Exception {
		java.nio.file.Path file = java.nio.file.Files.createTempFile("frames", ".sh");
		try {
			java.nio.file.Files.writeString(file, "f() {\n  local z=1\n  echo mark\n}\nf\n");
			Look look = look("source "+file+"\n");
			// source, then f
			assertEquals(2, look.callFrames.size());
			assertEquals("source", look.callFrames.get(0)[0]);
			assertFalse(look.frames.get(0).function);
			assertTrue(look.frames.get(0).locals.isEmpty());
			assertTrue(look.frames.get(1).function);
			assertEquals("1", String.valueOf(look.frames.get(1).locals.get("z")));
		} finally {
			java.nio.file.Files.deleteIfExists(file);
		}
	}

	@Test
	public void noFunctionNoFrames() throws Exception {
		Look look = look("x=1\necho mark\n");
		assertTrue(look.frames.isEmpty());
		assertEquals(new TreeMap<>(look.flat).keySet(), new TreeMap<>(look.globals).keySet());
	}

	@Test
	public void aLocalThatWasNotSetIsNotThere() throws Exception {
		Look look = look("f() {\n  local u v=3\n  echo mark\n}\nf\n");
		assertFalse(look.frames.get(0).locals.containsKey("u"));
		assertEquals("3", String.valueOf(look.frames.get(0).locals.get("v")));
	}
}
