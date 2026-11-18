package aeonics.manager.impl;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
		private Map<String, Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>>> store = new HashMap<>(); 
		
		public void declare(String type, Parameter parameter)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(parameter);
			
			synchronized(store)
			{
				String key = implodeName(type, parameter.name());
				Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> value = store.get(key);
				if( value == null )
					store.put(key, new Tuple<>(parameter.defaultValue(), new Tuple<>(null, parameter)));
				else
				{
					value.b.b = parameter;
					
					// a value set before the declaration (environment, system properties) must follow the declared rules
					if( value.a != null )
					{
						Data data = value.a;
						boolean valid = true;
						if( parameter.format().equals(Parameter.Format.JSON) && data.isString() )
						{
							// a text that is not valid JSON is refused, as a set refuses it
							try { data = Json.decode(data.asString()); }
							catch(Exception e) { valid = false; }
						}
						
						if( valid && parameter.validate(data) )
						{
							// the watchers that received the imported text are told the value it describes
							boolean decoded = data != value.a;
							value.a = data;
							if( decoded && value.b.a != null ) value.b.a.trigger(Tuple.of(key, value.a));
						}
						else
						{
							Manager.of(Logger.class).severe(Config.class, "Invalid value for parameter {}: the default value is used instead", key);
							value.a = parameter.defaultValue();
							if( value.b.a != null ) value.b.a.trigger(Tuple.of(key, value.a));
						}
					}
				}
			}
		}
		
		public Parameter definition(String type, String parameter)
		{
			if( type == null || type.isBlank() || parameter == null || parameter.isBlank() ) return null;
					
			String key = implodeName(type, parameter);
			Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> value = store.get(key);
			if( value == null ) return null;
			return value.b.b;
		}

		public Data get(String type, String name)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() ) return Data.empty();
			
			String key = implodeName(type, name);
			Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> value = store.get(key);
			if( value == null ) return Data.empty();
			return value.b.b.resolve(value.a, null);
		}
		
		public boolean contains(String type, String name)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() ) return false;
			
			String key = implodeName(type, name);
			return store.containsKey(key);
		}

		public Data set(String type, String name, Object value)
		{
			if( type == null || type.isBlank() || name == null || name.isBlank() )
			{
				Manager.of(Logger.class).fine(Config.class, "Ignoring invalid config parameter '{}:{}={}'", type, name, value);
				return Data.empty();
			}
			
			Data data = Data.of(value);
			synchronized(store)
			{
				String key = implodeName(type, name);
				Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> v = store.computeIfAbsent(key, (k) -> new Tuple<>(null, new Tuple<>(null, new Parameter(name.toLowerCase(Locale.ROOT).replace('_', '.')).optional(true).snapshotable(false))));
				
				if( v.b.b.format().equals(Parameter.Format.JSON) && data.isString() )
				{
					try { data = Json.decode(data.asString()); }
					catch(Exception e) { throw new IllegalArgumentException("Invalid value for parameter " + key + ": not a JSON value"); }
				}
					
				if( !v.b.b.validate(data) ) throw new IllegalArgumentException("Invalid value for parameter " + key);
				Data old = v.a;
				v.a = data;
				
				if( v.b.a != null ) v.b.a.trigger(Tuple.of(key, data));
				return old;
			}
		}

		public Data remove(String type, String name)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(name);
			
			synchronized(store)
			{
				String key = implodeName(type, name);
				Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> value = store.remove(key);
				if( value == null ) return null;
				
				if( value.b.a != null ) value.b.a.trigger(Tuple.of(key, null));
				return value.a;
			}
		}
		
		public void watch(String type, String name, BiConsumer<String, Data> callback)
		{
			Objects.requireNonNull(type);
			Objects.requireNonNull(name);
			
			String key = implodeName(type, name);
			Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>> value = null;
			synchronized(store)
			{
				value = store.get(key);
				if( value == null )
				{
					value = new Tuple<>(null, new Tuple<>(new Callback<Tuple<String, Data>, Config>(() -> Manager.of(Config.class)), new Parameter(name.toLowerCase(Locale.ROOT).replace('_', '.')).snapshotable(false)));
					store.put(key, value);
				}
				else if( value.b.a == null ) value.b.a = new Callback<Tuple<String, Data>, Config>(() -> Manager.of(Config.class));
			}
			value.b.a.then((v, config) -> callback.accept(v.a, v.b));
			// only the new watcher is told the current value: the others already know it
			try { callback.accept(key, value.a); }
			catch(Exception e) { Manager.of(Logger.class).warning(Config.class, e); }
		}
		
		public Map<String, Data> all(String type)
		{
			Map<String, Data> values = new HashMap<>();
			
			synchronized(store)
			{
				String prefix = sanitize(type) + ":";
				for( Map.Entry<String, Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>>> entry : store.entrySet() )
				{
					if( entry.getKey().startsWith(prefix) )
						values.put(entry.getValue().b.b.name(), entry.getValue().a);
				}
				return values;
			}
		}
		
		public Map<String, Map<String, Data>> all()
		{
			Map<String, Map<String, Data>> types = new HashMap<>();
			
			synchronized(store)
			{
				for( Map.Entry<String, Tuple<Data, Tuple<Callback<Tuple<String, Data>, Config>, Parameter>>> entry : store.entrySet() )
				{
					Tuple<String, String> name = explodeName(entry.getKey());
					types
						.computeIfAbsent(name.a, (key) -> new HashMap<>())
						.put(name.b, entry.getValue().a);
				}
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
				+ "A value whose parameter is not declared is not written to snapshots, until a declaration says otherwise.")
			.onCreate((data, instance) -> instance.importEnvironment("AEONICS_"));
	}
}
