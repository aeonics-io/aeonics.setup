package aeonics.manager.impl;

import java.io.Closeable;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import aeonics.manager.Executor;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Timeout;
import aeonics.manager.Lifecycle;
import aeonics.template.Template;
import aeonics.util.Callback;

public class DefaultTimeout extends Manager<Timeout>
{
	private static class Implementation extends Timeout implements Closeable
	{
		private final Object locker = new Object();
		private Queue<Tracker<?>> targets = new ConcurrentLinkedQueue<Timeout.Tracker<?>>();
		
		public <T> void watch(Tracker<T> tracker)
		{
			if( tracker == null ) return;
			targets.add(tracker);
			refresh();
		}
		
		public <T> void remove(Tracker<T> tracker)
		{
			if( tracker != null ) targets.remove(tracker);
		}
		
		/**
		 * Whether a refresh came since the loop started its current pass: the loop then runs a new pass instead of
		 * waiting, so a refresh made while it inspects the trackers is not missed
		 */
		private final AtomicBoolean pending = new AtomicBoolean(false);
		
		public void refresh()
		{
			pending.set(true);
			synchronized(locker)
			{
				locker.notifyAll();
			}
		}
		
		/**
		 * Whether this manager is closed: its loop ends
		 */
		private volatile boolean closed = false;
		
		public void close()
		{
			closed = true;
			refresh();
		}
		
		/**
		 * Whether the loop goes on: while the system runs and this manager is not closed. It ends at its next wake once the
		 * system has left the run phase, and at once when this manager is closed.
		 */
		private boolean running() { return !closed && Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN; }
		
		private void loop()
		{
			Manager.of(Executor.class).background(() -> 
			{
				String threadName = Thread.currentThread().getName();
				Thread.currentThread().setName(threadName + " :: Timeout Manager");
				try
				{
					while( running() )
					{
						pending.set(false);
						long at = -1;
						
						Iterator<Tracker<?>> i = targets.iterator();
						while( i.hasNext() )
						{
							@SuppressWarnings("unchecked")
							Tracker<Object> t = (Tracker<Object>) i.next();
							if( t == null ) { targets.remove(t); continue; }
							
							try
							{
								long d = t.delay();
								if( d < 0 ) { targets.remove(t); continue; }
								if( d > 0 ) { if( at == -1 || (System.currentTimeMillis() + d) < at ) at = System.currentTimeMillis() + d; continue; }
								// d == 0
								// the handlers are called with the target, or without one for a tracker created without a target;
								// a tracker whose target was garbage collected is dropped silently
								Object target = t.target();
								if( target != null || !t.lost() )
								{
									// this code is running in the background executor
									// so trigger the event in the normal executor
									Manager.of(Executor.class).normal(() -> t.onExpire().trigger(target));
								}
								targets.remove(t);
							}
							catch(Exception e)
							{
								Manager.of(Logger.class).fine(Timeout.class, e);
								targets.remove(t);
							}
						}
						
						try
						{
							synchronized(locker)
							{
								// checked again under the lock: a close or a refresh in between notifies before this wait
								if( !running() || pending.get() ) continue;
								if( at < 0 )
								{
									Manager.of(Logger.class).finest(Timeout.class, "No future elements to watch. Sleeping until further notice.");
									locker.wait();
								}
								else
								{
									long ms = at - System.currentTimeMillis();
									if( ms <= 0 ) continue;
									
									Manager.of(Logger.class).finest(Timeout.class, "Next timeout element is in {}ms. Sleeping.", ms);
									locker.wait(ms);
								}
							}
						}
						catch(InterruptedException e) { Thread.currentThread().interrupt(); return; }
					}
				}
				finally { Thread.currentThread().setName(threadName); }
			});
		}
	}
	
	protected Class<? extends DefaultTimeout.Implementation> defaultTarget() { return DefaultTimeout.Implementation.class; }
	protected Supplier<? extends DefaultTimeout.Implementation> defaultCreator() { return DefaultTimeout.Implementation::new; }

	@Override
	public Template<? extends Timeout> template()
	{
		return super.template()
			.summary("Non-blocking timeout manager")
			.description("This timeout manager will keep track of all trackers in a non-blocking efficient manner and will defer"
				+ "processing of expired elements to the Execution manager.")
			.onCreate((data, instance) ->
			{
				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN ) 
					((Implementation)instance).loop();
				else 
					// the lifecycle handlers are global: an instance replaced as the timeout manager before the phase does not start
					Lifecycle.before(Lifecycle.Phase.RUN, Callback.once(() -> 
					{
						if( Manager.of(Timeout.class) == instance ) ((Implementation)instance).loop();
					}));
			});
	}
}
