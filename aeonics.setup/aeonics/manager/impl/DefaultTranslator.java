package aeonics.manager.impl;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Translator;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.Hardware;
import aeonics.util.Json;

public class DefaultTranslator extends Manager<Translator>
{
	private static class Implementation extends Translator
	{
		private volatile String language = "en";
		
		/**
		 * Checks a language code: two lowercase ASCII letters, or null for the current language.
		 * @param language the language code, or null
		 * @return the language code, the current language for null
		 * @throws IllegalArgumentException if the code is not two lowercase ASCII letters
		 */
		private String code(String language)
		{
			if( language == null ) return language();
			if( !language.matches("^[a-z]{2}$") ) throw new IllegalArgumentException("Invalid language code: it must be two lowercase letters a-z");
			return language;
		}
		
		/**
		 * Sets the current language. Null resets it to the default language of this translator: the value of its
		 * {@code default} parameter when it is a valid language code, otherwise "en".
		 * @param language the language code, or null for the default language of this translator
		 * @throws IllegalArgumentException if the code is not null nor two lowercase ASCII letters
		 */
		public void language(String language)
		{
			if( language == null )
			{
				String fallback = valueOf("default").asString();
				language = fallback != null && fallback.matches("^[a-z]{2}$") ? fallback : "en";
			}
			this.language = code(language);
		}
		public String language() { return this.language; }
		
		/** the translations per language, every access is synchronized on it */
		private final Data cache = Data.map();

		public String get(String key, String language)
		{
			language = code(language);
			if( key == null || key.isBlank() ) return "";
			
			synchronized(cache)
			{
				preload(language);
				Data lang = cache.get(language);
				if( lang.containsKey(key) ) return lang.asString(key);
			}
			
			// a missing translation has no fallback to another language
			Manager.of(Logger.class).info(Translator.class, "Missing translation of key {} in language {}", key, language);
			return "";
		}

		public void set(Data keys, String language)
		{
			// the language is checked even when there is nothing to set
			super.set(keys, code(language));
		}

		public void set(String key, String text, String language)
		{
			language = code(language);
			if( key == null || key.isBlank() ) return;
			
			synchronized(cache)
			{
				preload(language);
				cache.get(language).put(key, text);
			}
		}
		
		public void clear(String language)
		{
			language = code(language);
			synchronized(cache) { cache.remove(language); }
		}
		
		public void clear()
		{
			synchronized(cache) { cache.clear(); }
		}
		
		private void preload(String language)
		{
			language = code(language);
			
			synchronized(cache)
			{
				if( cache.containsKey(language) ) return;
				
				Data lang = Data.map();
				try
				{
					// TODO : use a storage instead of direct file access
					
					Path dir = Paths.get(valueOf("folder").asString() + File.separatorChar + language);
					if( !dir.toFile().isDirectory() ) return;
					
					Files.walkFileTree(dir, new SimpleFileVisitor<Path>()
					{
						@Override
						public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException
						{
							if( !attrs.isRegularFile() || !Files.isReadable(file) ) return FileVisitResult.CONTINUE;
							
							if( file.toString().endsWith(".json") )
							{
								try
								{
									Hardware.RAM.waitForSpace(attrs.size()*2, 1000);
									
									Data values = Json.decode(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
									if( !values.isMap() ) throw new Exception("Invalid translation file " + file.toString());
									
									for( Map.Entry<String, Data> e : values.entrySet() ) lang.put(e.getKey(), e.getValue().asString());
								}
								catch(Exception x)
								{
									Manager.of(Logger.class).info(Translator.class, x);
								}
							}
							
							return FileVisitResult.CONTINUE;
						}
					});
				}
				catch(Exception e)
				{
					Manager.of(Logger.class).warning(Translator.class, e);
				}
				finally
				{
					cache.put(language, lang);
				}
			}
		}
	}
	
	protected Class<? extends DefaultTranslator.Implementation> defaultTarget() { return DefaultTranslator.Implementation.class; }
	protected Supplier<? extends DefaultTranslator.Implementation> defaultCreator() { return DefaultTranslator.Implementation::new; }

	@Override
	public Template<? extends Translator> template()
	{
		return super.template()
			.summary("Basic translator")
			.description("This translator implementation will load translations from JSON files in the target language folder. "
				+ "Every JSON file of a language folder is loaded, the files of its nested subfolders included. "
				+ "A key without a translation in the requested language gives an empty text and is logged: there is no fallback to another language. "
				+ "Translation files are lazily loaded at first use only (or after being cleared). "
				+ "Manually set entries will be available but will not be persisted.")
			.add(new Parameter("default")
				.summary("Default language")
				.description("The default language of the translator: an ISO-639 language code, two lowercase letters a-z.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.min(2).max(2)
				.rule(Parameter.Rule.LOWER)
				.defaultValue("en"))
			.add(new Parameter("folder")
				.summary("Resource folder")
				.description("The name of the folder from which translations can be loaded. That folder should contain one subfolder per language, named after its two lowercase letters language code.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("translations"))
			// the parameters are set on the instance before these handlers run: a null language is its default parameter
			.onCreate((data, instance) ->
			{
				instance.language(null);
			})
			.onUpdate((data, instance) ->
			{
				if( data.isMap("parameters") && data.get("parameters").containsKey("default") ) instance.language(null);
			});
	}
}
