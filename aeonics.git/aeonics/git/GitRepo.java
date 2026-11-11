package aeonics.git;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import aeonics.entity.Entity;
import aeonics.entity.Storage;
import aeonics.template.Item;
import aeonics.template.Parameter;
import aeonics.template.Relationship;
import aeonics.template.Template;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;

/**
 * A bare Git repository backed by a Storage entity, served over smart http by {@link GitEndpoints}.
 * <p>
 * Access to a repository is decided by the security manager:
 * {@code Security.granted(user, "git", {"repo": <repository>, "operation": <operation>})}, where the repository is
 * the entity name, which the request url must use exactly, and the operation is {@code read} to fetch or clone and
 * {@code write} to push. The access is refused unless a policy of the {@code git} scope allows it and none denies it.
 * For example, an allow policy whose rule matches the context property {@code repo} opens that repository to every
 * authenticated git caller.
 */
public class GitRepo extends Item<GitRepo.Type>
{
	public static class Type extends Entity
	{
		@Override
		public final String category() { return StringUtils.toLowerCase(GitRepo.class); }

		/**
		 * Returns the storage backend for this repository.
		 * @return the storage entity, or null if not configured
		 */
		public Storage.Type store()
		{
			Entity s = firstRelation("storage");
			return s == null ? null : s.<Storage.Type>cast();
		}

		/**
		 * Returns the root path in the storage.
		 * @return the root path
		 */
		public String root() { return valueOf("root").asString(); }

		/**
		 * Returns the default branch name.
		 * @return the branch name
		 */
		public String branch()
		{
			return valueOf("branch").asString();
		}

		/**
		 * Hook called after a push operation completes successfully.
		 * Override this method in a subclass to add custom behavior (e.g. compile, deploy).
		 *
		 * @param refs the refs that were updated (ref name -> Tuple(oldSha, newSha))
		 * @param affectedFiles the set of affected files (path, previous content, new content)
		 * @return a status message to send back to the git client
		 */
		public String onPush(Map<String, Tuple<String, String>> refs, Set<Triple<String, byte[], byte[]>> affectedFiles) { return ""; }
	}

	/**
	 * Tells whether a value is a valid branch name for the {@code branch} setting.
	 *
	 * @param value the setting value
	 * @return true if it follows the git ref name rule
	 */
	private static boolean isBranchName(String value)
	{
		try { Git.refName(value); return true; }
		catch(IllegalArgumentException e) { return false; }
	}

	protected Class<? extends GitRepo.Type> defaultTarget() { return GitRepo.Type.class; }
	protected Supplier<? extends GitRepo.Type> defaultCreator() { return GitRepo.Type::new; }
	protected Class<? extends GitRepo> category() { return GitRepo.class; }

	@Override
	public Template<? extends GitRepo.Type> template()
	{
		return super.template()
			.summary("Git Repository")
			.description("A bare Git repository backed by a Storage entity.")
			.add(new Parameter("root")
				.summary("Root path")
				.description("The root path in the storage.")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.bindable(false))
			.add(new Parameter("branch")
				.summary("Default branch")
				.description("The default branch name: the branch a push is applied from, and the one its owner creates the "
					+ "repository with. It follows the git ref name rule.")
				.format(Parameter.Format.TEXT)
				.rule(GitRepo::isBranchName)
				.optional(false)
				.bindable(false)
				.defaultValue("main"))
			.add(new Relationship("storage")
				.category(Storage.class)
				.summary("Storage")
				.description("The storage backend for this repository.")
				.max(1));
	}
}
