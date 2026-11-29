package us.bringardner.fsh.commands;

import java.io.IOException;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;
import us.bringardner.parley.files.FileSource;

public class Pwd extends ShellCommand{
	static String name = "pwd";
	static String help = "pwd [-LP]\n\tPrint the current directory.\n"
			+ "\t [-L] (default) Display the logical current working directory\n"
			+ "\t -P Display the physical current working directory (all symbolic links resolved).";
	
	public Pwd() {
		super(name, help);
	}

	@Override
	public int process(ShellContext ctx) throws IOException {
		int ret = 0;
		FileSource dir = ctx.console.getCurrentDirectory();
		// (set -P: physical, unless -L)
		boolean physical = ctx.console.isOptionEnabled(us.bringardner.fsh.Console.Option.DontFollowLinks);
		for(us.bringardner.fsh.Argument a : args) {
			String w = ""+a.getValue(ctx);
			if( w.equals("-P")) {
				physical = true;
			} else if( w.equals("-L")) {
				physical = false;
			}
		}
		if( physical ) {
			// every link in the path resolved (the library's canonical path resolves them on Windows,
			// where java.io.File's does not); written with '/' as every path fsh shows is
			ctx.stdout.println(dir.getCanonicalPath());
			return ret;
		}
		String pwd = dir.getAbsolutePath();
		
		ctx.stdout.println(pwd);
		return ret;
	}

}
