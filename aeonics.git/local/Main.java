package local;

import aeonics.Plugin;
import aeonics.manager.Config;
import aeonics.manager.Lifecycle;
import aeonics.manager.Lifecycle.Phase;
import aeonics.manager.Manager;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.git.Git;
import aeonics.git.GitRepo;
import aeonics.git.GitEndpoints;

public class Main extends Plugin
{
	public String summary() { return "Git v1.0.0"; }
	public String description() { return "Aeonics GIT Server"; }

	public void start()
	{
		Lifecycle.on(Phase.LOAD, this::onLoad);
		Lifecycle.on(Phase.RUN, this::onRun);
	}

	private void onLoad()
	{
		Factory.add(new GitRepo());

		Config config = Manager.of(Config.class);
		config.declare(Git.class, new Parameter("root")
			.summary("Git URL root")
			.description("The URL root prefix for git endpoints.")
			.format(Parameter.Format.TEXT)
			.defaultValue("/git"));
		config.declare(Git.class, new Parameter("scope")
			.summary("Token scope")
			.description("The required token scope for git operations.")
			.format(Parameter.Format.TEXT)
			.defaultValue("git"));
		config.declare(Git.class, new Parameter("objectsize")
			.summary("Maximum object size")
			.description("The maximum size in bytes of any git object, declared or decompressed, up to 999999999: a push holding a "
				+ "larger object is refused, and a stored object larger than the limit can no longer be read.")
			.format(Parameter.Format.NUMBER)
			.rule((value) -> value.matches("[1-9][0-9]{0,8}"))
			.defaultValue(Git.DEFAULT_OBJECT_LIMIT));
		config.watch(Git.class, "objectsize", (name, value) ->
			Git.objectLimit(value == null || value.isNull() ? Git.DEFAULT_OBJECT_LIMIT : value.asLong()));
	}

	private void onRun()
	{
		GitEndpoints.register();
	}
}
