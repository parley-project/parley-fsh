package us.bringardner.fsh.commands;

import java.io.IOException;
import java.util.List;

import us.bringardner.fsh.ShellCommand;
import us.bringardner.fsh.ShellContext;

/**
 * which: says what fsh will run for each name, so that cmd=$(which NAME) and then running $cmd runs what the
 * shell would. The names are looked up as the executor looks them up (type's order: alias, keyword, function,
 * builtin, then the program: the table of programs found before, PATH, the current directory), through the same
 * code (Type.describe and Programs). A program is its path (on any of the shell's file systems); the rest has no
 * path, and is its name, which runs it.
 */
public class Which extends ShellCommand{
	static String name = "which";
	static String help = "which [-a] COMMAND...\n"
			+ "\tSay what the shell will run for each COMMAND: the full path of a program, found as the shell looks for it\n"
			+ "\t(the first one, the hash table first), or the name itself for a builtin, function, alias or keyword,\n"
			+ "\twhich has no path, so that cmd=$(which NAME) runs what the shell would. Exit status 1 if one isn't found.\n"
			+ "\t-a, --all   print every match, not only the first";

	public Which() {
		super(name, help);
	}

	@Override
	public int process(ShellContext ctx) throws IOException {
		Args a = Args.parse(ctx, args, "a", "", false, "all:a");
		if( a.error != null ) {
			return a.fail(ctx, name);
		}
		int ret = 0;
		StringBuilder out = new StringBuilder();
		for (String cmd : a.operands) {
			List<String[]> ways = Type.describe(ctx, cmd, a.has('a'), false, false);
			if( ways.isEmpty()) {
				ret = 1;
			}
			for (String [] way : ways) {
				// (a program: its path; the rest has none: its name runs it)
				out.append(way[0].equals("file") ? way[2] : cmd).append('\n');
			}
		}
		ctx.stdout.print(out);
		ctx.stdout.flush();
		return ret;
	}
}
