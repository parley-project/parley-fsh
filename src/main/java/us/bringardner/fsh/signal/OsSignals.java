package us.bringardner.fsh.signal;

/**
 * The one place fsh catches, ignores and restores operating system signals.
 * <p>
 * The JDK has no supported way to do this: {@code sun.misc.Signal} (module {@code jdk.unsupported})
 * is the only one, and it is used nowhere else in Parley. If a supported API ever exists, this is
 * the only class that changes. (javac warns about the internal API once for each use below;
 * with release 11 it has no switch to turn that off.)
 */
public final class OsSignals {

	private OsSignals() {
	}

	/** What to do when a signal arrives (called on the JVM's signal thread). */
	@FunctionalInterface
	public interface Handler {
		void handle(Sig signal);
	}

	/**
	 * What a signal was set to before a call changed it. Only {@link OsSignals#restore} uses it,
	 * and {@link #isIgnored()} says whether the signal was being ignored (SIG_IGN).
	 */
	public static final class Disposition {
		private final sun.misc.SignalHandler handler;

		private Disposition(sun.misc.SignalHandler handler) {
			this.handler = handler;
		}

		public boolean isIgnored() {
			return handler == sun.misc.SignalHandler.SIG_IGN;
		}
	}

	/** An operating system signal, by name (without SIG) and number. */
	public static final class Sig {
		private final sun.misc.Signal signal;

		private Sig(sun.misc.Signal signal) {
			this.signal = signal;
		}

		/**
		 * @param name the name without SIG, such as INT
		 * @throws IllegalArgumentException if this system has no such signal
		 */
		public static Sig of(String name) {
			return new Sig(new sun.misc.Signal(name));
		}

		public String getName() {
			return signal.getName();
		}

		public int getNumber() {
			return signal.getNumber();
		}

		/** Sends this signal to this process. */
		public void raise() {
			sun.misc.Signal.raise(signal);
		}

		@Override
		public String toString() {
			return signal.toString();
		}
	}

	/**
	 * Calls the handler when the signal arrives.
	 * @return what the signal was set to before
	 * @throws IllegalArgumentException if the signal cannot be handled (the JVM uses it)
	 */
	public static Disposition install(Sig signal, Handler handler) {
		return new Disposition(sun.misc.Signal.handle(signal.signal, s -> handler.handle(signal)));
	}

	/**
	 * Ignores the signal (SIG_IGN), which programs started afterwards inherit.
	 * @return what the signal was set to before
	 */
	public static Disposition ignore(Sig signal) {
		return new Disposition(sun.misc.Signal.handle(signal.signal, sun.misc.SignalHandler.SIG_IGN));
	}

	/** Sets the signal back to what {@link #install} or {@link #ignore} returned. */
	public static void restore(Sig signal, Disposition previous) {
		sun.misc.Signal.handle(signal.signal, previous.handler);
	}
}
