package aeonics.git;

import java.nio.charset.StandardCharsets;

/**
 * The special file names of a pushed tree: submodules are not supported, so an entry that a file system resolves to
 * {@code .gitmodules}, at any depth, is refused.
 */
final class SpecialNames
{
	private SpecialNames() {}

	/**
	 * Tells whether a tree entry name resolves to {@code .gitmodules} on any file system.
	 *
	 * @param name the raw entry name
	 * @return true for {@code .gitmodules} and its Windows and macOS lookalikes
	 */
	static boolean isGitmodules(byte[] name)
	{
		return isNtfsDot(name, "gitmodules", "gi7eba") || isHfsDot(name, "gitmodules");
	}

	/**
	 * Tells whether Windows may resolve a name to {@code .<dotted>}, as git checks it: {@code .<dotted>} in any case,
	 * its 8.3 short name ({@code <first 6>~1} to {@code ~4}, or the hash based {@code <prefix>~<digits>}), followed
	 * only by spaces and dots up to the end or an alternate stream marker {@code :}.
	 *
	 * @param name the raw entry name
	 * @param dotted the name without its leading dot, in lowercase
	 * @param prefix the six character prefix of the hash based short name
	 * @return true if the name resolves to {@code .<dotted>} on Windows
	 */
	private static boolean isNtfsDot(byte[] name, String dotted, String prefix)
	{
		String text = new String(name, StandardCharsets.ISO_8859_1);
		int i;
		if( text.length() > dotted.length() && text.charAt(0) == '.' && text.regionMatches(true, 1, dotted, 0, dotted.length()) )
			i = dotted.length() + 1;
		else if( text.length() >= 8 && text.regionMatches(true, 0, dotted, 0, 6) && text.charAt(6) == '~'
			&& text.charAt(7) >= '1' && text.charAt(7) <= '4' )
			i = 8;
		else
		{
			// the fall-back short name: up to six characters of the prefix, a tilde and digits, eight characters in all
			boolean tilde = false;
			for( i = 0; i < 8; i++ )
			{
				if( i >= text.length() ) return false;
				char c = text.charAt(i);
				if( tilde ) { if( c < '0' || c > '9' ) return false; }
				else if( c == '~' )
				{
					i++;
					if( i >= text.length() || text.charAt(i) < '1' || text.charAt(i) > '9' ) return false;
					tilde = true;
				}
				else if( i >= 6 || c > 0x7F || Character.toLowerCase(c) != prefix.charAt(i) ) return false;
			}
		}
		for( ; i < text.length(); i++ )
		{
			char c = text.charAt(i);
			if( c == ':' ) return true;
			if( c != ' ' && c != '.' ) return false;
		}
		return true;
	}

	/**
	 * Tells whether macOS may resolve a name to {@code .<dotted>}: the name is {@code .<dotted>} in any case once the
	 * code points HFS+ ignores are removed.
	 *
	 * @param name the raw entry name
	 * @param dotted the name without its leading dot, in lowercase
	 * @return true if the name resolves to {@code .<dotted>} on macOS
	 */
	static boolean isHfsDot(byte[] name, String dotted)
	{
		int[] pos = { 0 };
		if( Bare.nextHfsChar(name, pos) != '.' ) return false;
		for( int k = 0; k < dotted.length(); k++ )
		{
			int c = Bare.nextHfsChar(name, pos);
			if( c > 127 || Character.toLowerCase(c) != dotted.charAt(k) ) return false;
		}
		int c = Bare.nextHfsChar(name, pos);
		return c == 0 || c == '/';
	}
}
