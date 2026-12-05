package aeonics.manager.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.Callback;
import aeonics.util.Tuples.Tuple;
import aeonics.util.Functions.BiConsumer;
import aeonics.util.Json;

public class DefaultConfig extends Manager<Config>
{
	private static class Implementation extends Config
	{
		/**
		 * The state of a parameter at one moment, replaced as a whole on each change: a read sees one consistent state
		 */
		private static class State
		{
			private final Parameter parameter;
			private final boolean declared;
			private final Data value;
			private final boolean removed;
			
			private State(Parameter parameter, boolean declared, Data value, boolean removed)
			{
				this.parameter = parameter;
				this.declared = declared;
				this.value = value;
				this.removed = removed;
			}
			
			/**
			 * The value watchers are told, the one a read returns: the value set or the default value, resolved, an
			 * empty value when there is neither, or null once removed
			 */
			private Data current()
			{
				return removed ? null : parameter.resolve(value, null);
			}
			
			/**
			 * Whether the parameter is known: declared or with a value, not only watched
			 */
			private boolean known() { return !removed && (declared || value != null); }
		}
		
		/**
		 * A parameter: its state, the number of changes made to it (under the lock) and its watchers
		 */
		private static class Entry
		{
			private volatile State state;
			private volatile long version = 0;
			private final Callback<Tuple<String, Data>, Config> watchers = new Callback<Tuple<String, Data>, Config>(() -> Manager.of(Config.class));
			
			private Entry(State state) { this.state = state; }
		}
		
		/**
		 * The parameters by full key. Reads go to it directly, changes hold the lock; the watchers are called once
		 * the lock is released, so a watcher may change the configuration in turn.
		 */
		private final Map<String, Entry> store = new ConcurrentHashMap<>();
		private final Object lock = new Object();
		
		/**
		 * The definition of a parameter that was not declared: optional, and never written to snapshots
		 */
		private static Parameter undeclared(String name)
		{
			return new Parameter(sanitize(name)).optional(true).snapshotable(false);
		}
		
		/**
		 * Whether two values are the same for the watchers
		 */
		private static boolean same(Data a, Data b)
		{
			if( a == null || b == null ) return a == b;
			return Json.encode(a).equals(Json.encode(b));
		}
		
		/**
		 * Replaces the state of a parameter, under the lock
		 * @return the version of this change
		 */
		private static long change(Entry entry, State state)
		{
			entry.state = state;
			return ++entry.version;
		}
		
		/**
		 * Tells the watchers the value of a change, outside of the lock. Changes made meanwhile may have been told
		 * before this one: the current value is then told again, so the last value a watcher is told is the current one.
		 */
		private void notify(String key, Entry entry, long version, Data value)
		{
			entry.watchers.trigger(Tuple.of(key, value));
			while( true )
			{
				Data current;
				synchronized(lock)
				{
					if( entry.version == version ) return;
					version = entry.version;
					current = entry.state.current();
				}
				entry.watchers.trigger(Tuple.of(key, current));
			}
		}
		
		public void declare(String type, Parameter parameter)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(parameter);
			
			String key = implodeName(type, parameter.name());
			Entry entry;
			Data after;
			long version;
			synchronized(lock)
			{
				entry = store.get(key);
				if( entry == null )
				{
					store.put(key, new Entry(new State(parameter, true, null, false)));
					return;
				}
				
				State before = entry.state;
				
				// a value set before the declaration (environment, system properties) must follow the declared rules
				Data value = before.value;
				if( value != null )
				{
					boolean valid = true;
					// a text that is not valid JSON is refused, as a set refuses it
					try { value = parameter.decode(value); }
					catch(Exception e) { valid = false; }
					
					if( !valid || !parameter.validate(value) )
					{
						Manager.of(Logger.class).severe(Config.class, "Invalid value for parameter {}: the default value is used instead", key);
						value = null;
					}
				}
				
				State state = new State(parameter, true, value, false);
				after = state.current();
				
				// the watchers are told when the value they see changes: a decoded or refused value, or another default.
				// An unchanged value keeps the version, so that a notification in progress does not tell it again
				if( same(before.current(), after) ) { entry.state = state; return; }
				version = change(entry, state);
			}
			notify(key, entry, version, after);
		}
		
		public Parameter definition(String type, String parameter)
		{
			if( type == null || type.isBlank() || parameter == null || parameter.isBlank() ) return null;
			
			Entry entry = store.get(implodeName(type, parameter));
			return entry == null ? null : entry.state.parameter;
		}

		public Data get(String type, String name)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() ) return Data.empty();
			
			Entry entry = store.get(implodeName(type, name));
			if( entry == null ) return Data.empty();
			State state = entry.state;
			return state.parameter.resolve(state.value, null);
		}
		
		public boolean contains(String type, String name)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() ) return false;
			
			Entry entry = store.get(implodeName(type, name));
			return entry != null && entry.state.known();
		}

		public boolean declared(String type, String name)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() ) return false;
			
			Entry entry = store.get(implodeName(type, name));
			return entry != null && entry.state.declared;
		}

		public Data set(String type, String name, Object value)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() )
			{
				Manager.of(Logger.class).fine(Config.class, "Ignoring invalid config parameter '{}:{}={}'", type, name, value);
				return Data.empty();
			}
			
			String key = implodeName(type, name);
			Data data = Data.of(value);
			Entry entry;
			Data old, previous, after;
			long version;
			synchronized(lock)
			{
				entry = store.get(key);
				State before = entry == null ? new State(undeclared(name), false, null, false) : entry.state;
				Parameter parameter = before.parameter;
				
				// no value clears the value set: the default applies, and must be accepted
				if( data == null || data.isNull() ) data = null;
				else
				{
					try { data = parameter.decode(data); }
					catch(Exception e) { throw new IllegalArgumentException("Invalid value for parameter " + key + ": not a JSON value"); }
				}
				
				if( !parameter.validate(data) ) throw new IllegalArgumentException("Invalid value for parameter " + key);
				
				// a parameter is created once a value is accepted: clearing an unknown one creates nothing
				if( entry == null && data == null ) return null;
				if( entry == null )
				{
					entry = new Entry(before);
					store.put(key, entry);
				}
				old = before.value;
				previous = before.current();
				State state = new State(parameter, before.declared, data, false);
				after = state.current();
				
				// the value is stored, but the watchers are only told a change of the value a read returns: an unchanged
				// one keeps the version, so that a notification in progress does not tell it again
				if( same(previous, after) ) { entry.state = state; return old; }
				version = change(entry, state);
			}
			
			notify(key, entry, version, after);
			return old;
		}

		public Data remove(String type, String name)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(name);
			
			String key = implodeName(type, name);
			Entry entry;
			State before;
			long version;
			synchronized(lock)
			{
				entry = store.remove(key);
				if( entry == null ) return null;
				before = entry.state;
				version = change(entry, new State(before.parameter, false, null, true));
			}
			
			notify(key, entry, version, null);
			return before.value;
		}
		
		public void watch(String type, String name, BiConsumer<String, Data> callback)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(name);
			
			String key = implodeName(type, name);
			Entry entry;
			Data current;
			long version;
			synchronized(lock)
			{
				entry = store.computeIfAbsent(key, (k) -> new Entry(new State(undeclared(name), false, null, false)));
				entry.watchers.then((v, config) -> callback.accept(v.a, v.b));
				current = entry.state.current();
				version = entry.version;
			}
			
			// only the new watcher is told the current value: the others already know it. A change made meanwhile may
			// have been told before: the current value is then told again, so the last one is the current one
			while( true )
			{
				try { callback.accept(key, current); }
				catch(Exception e) { Manager.of(Logger.class).warning(Config.class, e); }
				synchronized(lock)
				{
					if( entry.version == version ) return;
					version = entry.version;
					current = entry.state.current();
				}
			}
		}
		
		public Map<String, Data> all(String type)
		{
			Map<String, Data> values = new HashMap<>();
			String prefix = sanitize(type) + ":";
			for( Map.Entry<String, Entry> entry : store.entrySet() )
			{
				State state = entry.getValue().state;
				if( entry.getKey().startsWith(prefix) && state.known() )
					values.put(entry.getKey().substring(prefix.length()), state.value);
			}
			return values;
		}
		
		public Map<String, Map<String, Data>> all()
		{
			Map<String, Map<String, Data>> types = new HashMap<>();
			for( Map.Entry<String, Entry> entry : store.entrySet() )
			{
				State state = entry.getValue().state;
				if( !state.known() ) continue;
				Tuple<String, String> name = explodeName(entry.getKey());
				types
					.computeIfAbsent(name.a, (key) -> new HashMap<>())
					.put(name.b, state.value);
			}
			return types;
		}
	}
	
	protected Class<? extends DefaultConfig.Implementation> defaultTarget() { return DefaultConfig.Implementation.class; }
	protected Supplier<? extends DefaultConfig.Implementation> defaultCreator() { return DefaultConfig.Implementation::new; }

	@Override
	public Template<? extends Config> template()
	{
		return super.template()
			.summary("In memory configuration")
			.description("Stores all the configuration parameters directly in memory. The environment variables and system properties "
				+ "whose name starts with AEONICS_ are imported, and nothing else of the process environment: a plugin imports its own prefix. "
				+ "A double underscore separates the entity type from the parameter name, and a single underscore is a dot on either side: "
				+ "AEONICS_ENTITY_TYPE__PARAMETER_NAME is the parameter parameter.name of the entity type aeonics.entity.type. "
				+ "A name without a double underscore is not imported. "
				+ "A value whose parameter is not declared is not written to snapshots, until a declaration says otherwise. "
				+ "A parameter holds no value until one is set: its default applies.")
			.onCreate((data, instance) -> instance.importEnvironment("AEONICS_"));
	}
}
