package aeonics.git;

public class Git
{
	private Git() {}

	/**
	 * Checks a branch or tag name, without its {@code refs/heads/} or {@code refs/tags/} prefix, against the
	 * git ref name rules (git check-ref-format). The name is checked as given and never normalised, so a name
	 * is either used exactly as received or refused.
	 *
	 * <ul>
	 *   <li>slash separated components, so {@code feature/foo} is a valid branch name;</li>
	 *   <li>no empty component: no leading, trailing or doubled {@code /};</li>
	 *   <li>no component that begins with {@code .} or ends with {@code .lock};</li>
	 *   <li>no {@code ..}, no {@code @{}, no trailing {@code .} and not the single name {@code @};</li>
	 *   <li>not the name {@code HEAD} and no leading {@code -} (git branch refuses both);</li>
	 *   <li>no space, {@code ~ ^ : ? * [ \} or control character. Git only refuses the ASCII control characters,
	 *       the other ones are refused as well because a storage path cannot hold them.</li>
	 * </ul>
	 *
	 * @param name the branch or tag name, e.g. {@code "main"} or {@code "feature/foo"}
	 * @return the name, unchanged
	 * @throws IllegalArgumentException if the name is not a valid branch or tag name
	 */
	public static String refName(String name)
	{
		if( name == null || name.isEmpty() || name.equals("@") || name.equals("HEAD") || name.startsWith("-")
			|| name.endsWith(".") || name.contains("..") || name.contains("@{") )
			throw new IllegalArgumentException("Invalid ref name: " + name);

		for( int i = 0; i < name.length(); i++ )
		{
			char c = name.charAt(i);
			if( Character.isISOControl(c) || " ~^:?*[\\".indexOf(c) >= 0 )
				throw new IllegalArgumentException("Invalid ref name: " + name);
		}

		for( String component : name.split("/", -1) )
		{
			if( component.isEmpty() || component.startsWith(".") || component.endsWith(".lock") )
				throw new IllegalArgumentException("Invalid ref name: " + name);
		}

		return name;
	}

	/**
	 * Parses the branch name from a HEAD symbolic ref string.
	 * Handles multi-segment branch names like {@code feature/foo}.
	 * @param head the raw HEAD content, e.g. {@code "ref: refs/heads/main\n"}
	 * @return the branch name, e.g. {@code "main"} or {@code "feature/foo"}
	 * @throws IllegalStateException if HEAD is not a symbolic ref to a valid branch name
	 */
	public static String headBranch(String head)
	{
		String prefix = "ref: refs/heads/";
		if( head == null || !head.startsWith(prefix) )
			throw new IllegalStateException("HEAD is not a symbolic ref to a branch: " + head);

		String branch = head.endsWith("\n") ? head.substring(prefix.length(), head.length() - 1) : head.substring(prefix.length());
		try { return refName(branch); }
		catch(IllegalArgumentException e) { throw new IllegalStateException("HEAD is not a symbolic ref to a branch: " + head, e); }
	}
}
