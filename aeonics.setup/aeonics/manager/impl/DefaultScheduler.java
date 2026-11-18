package aeonics.manager.impl;

import java.io.Closeable;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.Step.Origin;
import aeonics.manager.Executor;
import aeonics.manager.Lifecycle;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Scheduler.Cron;
import aeonics.template.Template;
import aeonics.util.Callback;
import aeonics.util.Snapshotable.SnapshotMode;

public class DefaultScheduler extends Manager<Scheduler>
{
	public static void register()
	{
		// calling this method will force initialization of all private static members
	}
	
	/**
	 * The queue the loop of the data origin waits on: a scheduler that replaced it also wakes that one, so the loop
	 * moves to the queue of the scheduler in place
	 */
	private static volatile DelayQueue<Due> watched = null;
	
	private static final Origin.Background origin = new Origin() { }
		.target(Origin.Background.class)
		.creator(Origin.Background::new)
		.template()
		.summary("Scheduler data origin")
		.description("This data origin is used by the Scheduler to inject messages in the system.")
		.create(Data.map().put("id", "10000000-1700000000000000"))
		.internal(true)
		.snapshotMode(SnapshotMode.UPDATE)
		.name("Scheduler")
		.<Origin.Background>cast()
		.run(() ->
		{
			// the loop runs while the system runs: it ends at its next wake once the system has left the run phase, and
			// at once when the scheduler is closed
			String threadName = Thread.currentThread().getName();
			Thread.currentThread().setName(threadName + " :: Scheduler Manager");
			try
			{
				while( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN && !DefaultScheduler.origin.stopping() )
				{
					// the loop works on the queue of the scheduler in place
					Scheduler current = Manager.of(Scheduler.class);
					if( !(current instanceof Implementation) ) { watched = null; return; }
					DelayQueue<Due> queue = ((Implementation) current).once;
					watched = queue;
					
					// the one-shot tasks that are due and the pending wake-ups, before the crons are inspected; then a
					// refresh queues a wake-up again, which ends the wait below: a cron added during the inspection is
					// not missed
					for( Due due = queue.poll(); due != null; due = queue.poll() )
						due.run();
					((Implementation) current).woken.set(false);
					
					ZonedDateTime now = ZonedDateTime.now().withNano(0);
					ZonedDateTime next = null;
					for( Cron.Type c : Registry.of(Cron.class) )
					{
						if( c == null ) continue;
						
						// a cron whose next occurrence cannot be computed is unregistered without running its task: the other ones go on
						ZonedDateTime future;
						try
						{
							future = c.next(false);
							if( future == null ) continue;
							
							if( future.isEqual(now) || future.isBefore(now) )
							{
								// the next occurrence is computed before the task runs, so a failure does not run it again on every pass
								future = c.next(true);
								Manager.of(Logger.class).finest(Scheduler.class, "Task {} ({}) is executed now", c.id(), c.name());
								Manager.of(Executor.class).normal(() -> c.accept(now));
							}
						}
						catch(Exception e)
						{
							Manager.of(Logger.class).warning(Scheduler.class, "Task {} ({}) unregistered: its next occurrence cannot be computed", c.id(), c.name());
							Manager.of(Logger.class).fine(Scheduler.class, e);
							// the registry only removes a cron once its internal flag is cleared
							c.internal(false);
							Registry.of(Cron.class).remove(c);
							continue;
						}
						
						if( next == null || (future != null && future.isBefore(next)) )
							next = future;
					}
					
					long ms = next == null ? Long.MAX_VALUE : ChronoUnit.MILLIS.between(now, next);
					if( ms <= 0 ) continue;
					
					// waits for the next cron, or less when a one-shot task is due or a wake-up is queued meanwhile:
					// the queue holds them, so none is missed while the loop inspects the crons
					try
					{
						Due due = queue.poll(ms, TimeUnit.MILLISECONDS);
						if( due != null ) due.run();
					}
					catch(InterruptedException e) { Thread.currentThread().interrupt(); return; }
				}
			}
			finally { Thread.currentThread().setName(threadName); }
		});
	
	/**
	 * A due time of the scheduler loop: a one-shot task, or a wake-up of the loop without a task
	 */
	private static class Due implements Delayed
	{
		private final long at;
		private final Consumer<ZonedDateTime> task;
		
		private Due(long at, Consumer<ZonedDateTime> task) { this.at = at; this.task = task; }
		
		public long getDelay(TimeUnit unit) { return unit.convert(at - System.currentTimeMillis(), TimeUnit.MILLISECONDS); }
		
		public int compareTo(Delayed other) { return Long.compare(at, ((Due) other).at); }
		
		/**
		 * Runs the one-shot task with the current time, a wake-up does nothing
		 */
		private void run()
		{
			if( task == null ) return;
			ZonedDateTime now = ZonedDateTime.now();
			Manager.of(Logger.class).finest(Scheduler.class, "One shot task is executed now");
			Manager.of(Executor.class).normal(() -> task.accept(now));
		}
	}
	
	private static class Implementation extends Scheduler implements Closeable
	{
		/**
		 * The one-shot tasks and the wake-ups of the loop, by due time: adding one that is due earlier ends the
		 * current wait of the loop
		 */
		private final DelayQueue<Due> once = new DelayQueue<Due>();
		
		/**
		 * Whether a wake-up is already queued and not yet seen by the loop: one is enough
		 */
		private final AtomicBoolean woken = new AtomicBoolean(false);
		
		public void at(Consumer<ZonedDateTime> task, ZonedDateTime time)
		{
			ZonedDateTime now = ZonedDateTime.now();
			
			if( time.isBefore(now) )
			{
				Manager.of(Executor.class).priority(() -> task.accept(now));
				return;
			}
			// rounded up to the millisecond: never before its time
			Instant instant = time.toInstant();
			long at = instant.toEpochMilli() + (instant.getNano() % 1_000_000 == 0 ? 0 : 1);
			once.add(new Due(at, task));
			wakeWatched();
		}

		public void refresh()
		{
			if( woken.compareAndSet(false, true) ) once.add(new Due(System.currentTimeMillis(), null));
			wakeWatched();
		}
		
		/**
		 * Wakes the loop when it waits on the queue of another scheduler, the one this scheduler replaced
		 */
		private void wakeWatched()
		{
			DelayQueue<Due> queue = watched;
			if( queue != null && queue != once ) queue.add(new Due(System.currentTimeMillis(), null));
		}
		
		public void close()
		{
			if( origin == null )
				return;
			
			origin.stop();
			refresh();
		}
	}
	
	protected Class<? extends DefaultScheduler.Implementation> defaultTarget() { return DefaultScheduler.Implementation.class; }
	protected Supplier<? extends DefaultScheduler.Implementation> defaultCreator() { return DefaultScheduler.Implementation::new; }

	@Override
	public Template<? extends Scheduler> template()
	{
		return super.template()
			.summary("Task scheduler")
			.description("This task scheduler is designed to optimize the processing power by sleeping until the next task has to run instead of waking up at regular interval. "
				+ "This allows a finer granularity in task scheduling without requiring constant checks.")
			.onCreate((data, instance) -> 
			{
				if( Manager.of(Lifecycle.class).phase() == Lifecycle.Phase.RUN )
				{
					origin.start();
				}
				else
				{
					// the lifecycle handlers are global: an instance replaced as the scheduler before the phase does not start
					Lifecycle.before(Lifecycle.Phase.RUN, Callback.once(() -> {
						if( Manager.of(Scheduler.class) == instance ) origin.start();
					}));
				}
			});
	}
}
