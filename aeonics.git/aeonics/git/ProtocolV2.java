package aeonics.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import aeonics.http.HttpException;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Tuple;

/**
 * Handles wire protocol v2 requests and responses for the Git HTTP transport protocol.
 * Protocol v2 is negotiated via the Git-Protocol: version=2 request header.
 */
public class ProtocolV2
{
	/**
	 * Writes a delimiter packet ("0001") to the output stream.
	 * In protocol v2 the delimiter separates the command/capabilities section
	 * from the command arguments section.
	 *
	 * @param out the output stream
	 * @throws IOException if writing fails
	 */
	public static void writeDelim(OutputStream out) throws IOException
	{
		out.write("0001".getBytes(StandardCharsets.US_ASCII));
	}

	/**
	 * Encodes the Git protocol v2 capability advertisement returned for
	 * GET /info/refs?service=git-upload-pack when the client sends
	 * Git-Protocol: version=2.
	 * <p>
	 * No {@code # service=} preamble and no ref lines are included;
	 * only the version line, capability lines, and a flush packet.
	 *
	 * @return the full pkt-line encoded capability advertisement
	 */
	public static byte[] encodeCapabilityAdvertisement()
	{
		try
		{
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ProtocolV1.writePktLine(out, "version 2");
			ProtocolV1.writePktLine(out, "agent=aeonics-git/1.0");
			ProtocolV1.writePktLine(out, "ls-refs=unborn");
			ProtocolV1.writePktLine(out, "fetch=shallow");
			ProtocolV1.writePktLine(out, "object-format=sha1");
			ProtocolV1.writeFlush(out);
			return out.toByteArray();
		}
		catch (IOException e)
		{
			throw new RuntimeException("Failed to encode capability advertisement", e);
		}
	}

	/**
	 * Peeks at the capability section pkt-lines of a v2 request body to determine
	 * the command. Scans all lines before the {@code 0001} delimiter or {@code 0000}
	 * flush, so it correctly handles bodies where capability lines (e.g.
	 * {@code object-format=sha1}) precede the {@code command=} line.
	 *
	 * @param body the request body, one char per byte
	 * @return the command name (e.g. {@code "ls-refs"} or {@code "fetch"}), or
	 *         {@code null} if no {@code command=} line is found in the capability section
	 */
	public static String parseCommand(String body)
	{
		if( body == null || body.length() < 4 ) return null;

		int i = 0;

		while( i + 4 <= body.length() )
		{
			int len = pktLength(body, i);
			if( len < 0 ) return null;
			if( len == 0 || len == 1 ) break; // flush (0000) or delimiter (0001) - end of capability section

			String line = body.substring(i + 4, i + len).trim();
			i += len;

			if( line.startsWith("command=") )
				return line.substring("command=".length());
		}

		return null;
	}

	/**
	 * Reads the pkt-line length at the given position.
	 * <p>
	 * The length is 4 ASCII hexadecimal digits. It is either {@code 0} (flush), {@code 1} (delimiter),
	 * or the size of the whole line including those 4 digits: at least 4, and the line must fit in the body.
	 *
	 * @param body the request body, one char per byte
	 * @param i    the position of the length
	 * @return the length, or {@code -1} if there is no valid pkt-line length at that position
	 */
	private static int pktLength(String body, int i)
	{
		if( i + 4 > body.length() ) return -1;

		String hex = body.substring(i, i + 4);
		if( !StringUtils.isHexa(hex) ) return -1;
		int len = Integer.parseInt(hex, 16);

		if( len == 0 || len == 1 ) return len;
		if( len < 4 || i + len > body.length() ) return -1;
		return len;
	}

	/**
	 * Walks a pkt-line encoded body and returns the argument lines that follow
	 * the {@code 0001} delimiter (or start of body if no delimiter is present).
	 * <p>
	 * Phase 1: skip pkt-lines until a {@code 0001} delimiter or {@code 0000} flush
	 * is encountered - these are the command/capability lines.
	 * Phase 2: collect pkt-line payloads until the next {@code 0000} flush - these
	 * are the command argument lines.
	 *
	 * @param body    the request body, one char per byte
	 * @param context a short label used in error messages (e.g. {@code "ls-refs"})
	 * @return the list of trimmed argument line strings
	 * @throws HttpException 400 if the pkt-line framing is corrupt
	 */
	private static List<String> parseArgLines(String body, String context)
	{
		List<String> args = new ArrayList<>();
		int i = 0;

		// --- Phase 1: skip command + capabilities section (up to 0001 delimiter) ---
		while( i < body.length() )
		{
			int len = pktLength(body, i);
			if( len < 0 ) throw new HttpException(400, "Corrupted or invalid " + context + " request header");

			if( len == 1 ) { i += 4; break; } // delimiter packet 0001
			if( len == 0 ) { i += 4; break; } // flush without delimiter - treat as end of section
			i += len; // skip command/capability lines
		}

		// --- Phase 2: collect argument lines (up to 0000 flush) ---
		while( i < body.length() )
		{
			int len = pktLength(body, i);
			if( len < 0 ) throw new HttpException(400, "Corrupted or invalid " + context + " request args");

			if( len == 0 ) { i += 4; break; } // flush packet - end of args
			if( len == 1 ) throw new HttpException(400, "Unexpected delimiter in the " + context + " request args");

			args.add(body.substring(i + 4, i + len).trim());
			i += len;
		}

		return args;
	}

	/**
	 * Decodes a protocol v2 ls-refs request body into its parsed arguments.
	 * <p>
	 * The request body format is:
	 * <ol>
	 *   <li>pkt-lines until {@code 0001} (delimiter) - command and client
	 *       capabilities, skipped</li>
	 *   <li>pkt-lines until {@code 0000} (flush) - command arguments:
	 *       {@code symrefs}, {@code peel}, and {@code ref-prefix &lt;value&gt;}</li>
	 * </ol>
	 *
	 * @param body the request body, one char per byte
	 * @return {@code Tuple.of(symrefs, Tuple.of(peel, prefixes))}
	 */
	public static Tuple<Boolean, Tuple<Boolean, List<String>>> decodeLsRefsRequest(String body)
	{
		boolean symrefs = false;
		boolean peel = false;
		List<String> prefixes = new ArrayList<>();

		for( String line : parseArgLines(body, "ls-refs") )
		{
			if( line.equals("symrefs") )
				symrefs = true;
			else if( line.equals("peel") )
				peel = true;
			else if( line.startsWith("ref-prefix ") )
				// the body holds the raw bytes: a ref name is UTF-8
				prefixes.add(new String(line.substring("ref-prefix ".length()).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
		}

		return Tuple.of(symrefs, Tuple.of(peel, prefixes));
	}

	/**
	 * Tells whether a protocol v2 ls-refs request asks for HEAD even when it points to an unborn branch.
	 *
	 * @param body the request body, one char per byte
	 * @return true if the request has the {@code unborn} argument
	 */
	public static boolean decodeLsRefsUnborn(String body)
	{
		return parseArgLines(body, "ls-refs").contains("unborn");
	}

	/**
	 * Encodes a protocol v2 ls-refs response, without peeled ids.
	 *
	 * @param refs       the refs to advertise (ref name -> SHA hex)
	 * @param symrefs    whether to include symref targets
	 * @param peel       whether to include peeled tags (no ref is peeled here)
	 * @param prefixes   the ref prefixes the client requested
	 * @param headBranch the branch HEAD currently points to (e.g. {@code "main"})
	 * @return the full pkt-line encoded ls-refs response
	 */
	public static byte[] encodeLsRefsResponse(Map<String, String> refs, boolean symrefs, boolean peel, List<String> prefixes, String headBranch)
	{
		return encodeLsRefsResponse(refs, symrefs, peel, prefixes, headBranch, false);
	}

	/**
	 * Encodes a protocol v2 ls-refs response, with an unborn HEAD when asked, without peeled ids: see
	 * {@link #encodeLsRefsResponse(Map, Map, boolean, boolean, List, String, boolean)} for the rules.
	 *
	 * @param refs       the refs to advertise (ref name -> SHA hex)
	 * @param symrefs    whether to include symref targets
	 * @param peel       whether to include peeled tags (no ref is peeled here)
	 * @param prefixes   the ref prefixes the client requested
	 * @param headBranch the branch HEAD currently points to (e.g. {@code "main"})
	 * @param unborn     whether the client asked for HEAD when it points to an unborn branch
	 * @return the full pkt-line encoded ls-refs response
	 */
	public static byte[] encodeLsRefsResponse(Map<String, String> refs, boolean symrefs, boolean peel, List<String> prefixes, String headBranch, boolean unborn)
	{
		return encodeLsRefsResponse(refs, Collections.emptyMap(), symrefs, peel, prefixes, headBranch, unborn);
	}

	/**
	 * Encodes a protocol v2 ls-refs response, as git answers it:
	 * <ul>
	 *   <li>without prefixes every ref is listed, otherwise only the refs whose name starts with one of them,
	 *       HEAD included (so HEAD is listed for the prefix {@code HEAD}, never for {@code refs/heads/});</li>
	 *   <li>each ref line is {@code <sha> <refname>}; with {@code symrefs}, HEAD carries
	 *       {@code symref-target:refs/heads/<headBranch>}; with {@code peel}, a ref to an annotated tag carries
	 *       {@code peeled:<id>}, the id of the object the tag finally points to;</li>
	 *   <li>with {@code unborn} and {@code symrefs}, a HEAD pointing to a branch without commits is listed as
	 *       {@code unborn HEAD}, so that a clone of an empty repository checks out that branch; git lists nothing
	 *       for it without {@code symrefs}.</li>
	 * </ul>
	 *
	 * @param refs       the refs to advertise (ref name -> SHA hex)
	 * @param peeled     the peeled id of each ref to an annotated tag (ref name -> SHA hex), see
	 *                   {@link Operations#peeled(aeonics.entity.Storage.Type, String, Map)}
	 * @param symrefs    whether to include symref targets
	 * @param peel       whether to include peeled tags
	 * @param prefixes   the ref prefixes the client requested
	 * @param headBranch the branch HEAD currently points to (e.g. {@code "main"})
	 * @param unborn     whether the client asked for HEAD when it points to an unborn branch
	 * @return the full pkt-line encoded ls-refs response
	 */
	public static byte[] encodeLsRefsResponse(Map<String, String> refs, Map<String, String> peeled, boolean symrefs, boolean peel, List<String> prefixes, String headBranch, boolean unborn)
	{
		try
		{
			ByteArrayOutputStream out = new ByteArrayOutputStream();

			for( Map.Entry<String, String> entry : refs.entrySet() )
			{
				String name = entry.getKey();
				String sha = entry.getValue();

				if( !prefixes.isEmpty() && prefixes.stream().noneMatch(name::startsWith) ) continue;

				StringBuilder line = new StringBuilder();
				line.append(sha).append(' ').append(name);

				if( symrefs && name.equals("HEAD") && headBranch != null && !headBranch.isEmpty() )
					line.append(" symref-target:refs/heads/").append(headBranch);
				if( peel && peeled.containsKey(name) )
					line.append(" peeled:").append(peeled.get(name));

				ProtocolV1.writePktLine(out, line.toString());
			}

			boolean headPrefixAllowed = prefixes.isEmpty() || prefixes.stream().anyMatch("HEAD"::startsWith);
			if( unborn && symrefs && headPrefixAllowed && !refs.containsKey("HEAD") && headBranch != null && !headBranch.isEmpty() )
				ProtocolV1.writePktLine(out, "unborn HEAD symref-target:refs/heads/" + headBranch);

			ProtocolV1.writeFlush(out);
			return out.toByteArray();
		}
		catch (IOException e)
		{
			throw new RuntimeException("Failed to encode ls-refs response", e);
		}
	}

	/**
	 * Decodes a protocol v2 fetch request body into its parsed arguments.
	 * <p>
	 * The request body format is:
	 * <ol>
	 *   <li>pkt-lines until {@code 0001} (delimiter) - command and client
	 *       capabilities, skipped</li>
	 *   <li>pkt-lines until {@code 0000} (flush) - command arguments:
	 *       {@code want &lt;sha&gt;}, {@code have &lt;sha&gt;}, {@code done},
	 *       and capability flags such as {@code thin-pack}, {@code ofs-delta},
	 *       {@code no-progress}</li>
	 * </ol>
	 *
	 * @param body the request body, one char per byte
	 * @return {@code Tuple.of(Tuple.of(wants, haves), Tuple.of(done, flags))}
	 */
	public static Tuple<Tuple<Set<String>, Set<String>>, Tuple<Boolean, Set<String>>> decodeFetchRequest(String body)
	{
		Set<String> wants = new LinkedHashSet<>();
		Set<String> haves = new LinkedHashSet<>();
		Set<String> flags = new LinkedHashSet<>();
		boolean done = false;

		for( String line : parseArgLines(body, "fetch") )
		{
			if( line.startsWith("want ") )
				wants.add(ProtocolV1.objectId(line.substring(5)));
			else if( line.startsWith("have ") )
				haves.add(ProtocolV1.objectId(line.substring(5)));
			else if( line.equals("done") )
				done = true;
			else if( !line.isEmpty() )
				flags.add(line);
		}

		return Tuple.of(Tuple.of(wants, haves), Tuple.of(done, flags));
	}

	/**
	 * Extracts the shallow arguments from the flags of a decoded fetch request.
	 *
	 * @param flags the fetch request flags, as returned by {@link #decodeFetchRequest(String)}
	 * @return the shallow boundaries declared by the client and the requested depth (0 if none)
	 * @throws HttpException if the client requests a deepen mode other than a depth
	 */
	public static Tuple<Set<String>, Integer> decodeFetchShallow(Set<String> flags)
	{
		Set<String> shallows = new LinkedHashSet<>();
		int depth = 0;

		for( String line : flags )
		{
			if( line.startsWith("shallow ") )
				shallows.add(ProtocolV1.objectId(line.substring(8).trim()));
			else if( line.startsWith("deepen ") )
			{
				try { depth = Integer.parseInt(line.substring(7).trim()); }
				catch(NumberFormatException e) { throw new HttpException(400, "Invalid deepen line"); }
				if( depth <= 0 ) throw new HttpException(400, "Invalid deepen line");
			}
			else if( line.startsWith("deepen-") )
				throw new HttpException(400, "Unsupported shallow request: " + line);
		}

		return Tuple.of(shallows, depth);
	}

	/**
	 * Encodes a protocol v2 fetch response.
	 * <p>
	 * When {@code done} is {@code false} (incremental negotiation phase), only the
	 * acknowledgments section is written - no packfile is included. When {@code done}
	 * is {@code true}, a complete packfile wrapped in side-band-64k is written.
	 * <p>
	 * Packfile format: {@code PACK} signature + version 2 (int) + object count (int)
	 * + per-object variable-length type+size header + zlib-compressed content
	 * + SHA-1 trailer. The packfile is then chunked into side-band-64k frames with
	 * band byte {@code 0x01}.
	 *
	 * @param result     the pull result: {@code result.a} is the ACK sha or
	 *                   {@code null}, {@code result.b} is the list of
	 *                   (type, content) object pairs
	 * @param done       whether the client sent {@code done} (packfile expected)
	 * @param noProgress whether to suppress progress output (currently unused)
	 * @return the full protocol v2 fetch response bytes
	 */
	public static byte[] encodeFetchResponse(Tuple<String, List<Tuple<String, byte[]>>> result, boolean done, boolean noProgress)
	{
		return encodeFetchResponse(result, done, noProgress, Collections.emptySet());
	}

	/**
	 * Encodes a protocol v2 fetch response. When a packfile is sent, it is preceded by a shallow-info section
	 * listing the boundary commits the client must record as shallow, if any.
	 *
	 * @param result     the pull result: {@code result.a} is the ACK sha or
	 *                   {@code null}, {@code result.b} is the list of
	 *                   (type, content) object pairs
	 * @param done       whether the client sent {@code done} (packfile expected)
	 * @param noProgress whether to suppress progress output (currently unused)
	 * @param shallow    the boundary commits among the sent commits
	 * @return the full protocol v2 fetch response bytes
	 */
	public static byte[] encodeFetchResponse(Tuple<String, List<Tuple<String, byte[]>>> result, boolean done, boolean noProgress, Set<String> shallow)
	{
		try
		{
			String match = result.a;
			List<Tuple<String, byte[]>> objects = result.b;

			ByteArrayOutputStream out = new ByteArrayOutputStream();

			if( !done )
			{
				// --- Incremental negotiation: acknowledgments only, no packfile ---
				ProtocolV1.writePktLine(out, "acknowledgments");
				if( match != null )
					ProtocolV1.writePktLine(out, "ACK " + match);
				else
					ProtocolV1.writePktLine(out, "NAK");
				ProtocolV1.writeFlush(out);
				return out.toByteArray();
			}

			// --- Done: build and send packfile ---
			if( !shallow.isEmpty() )
			{
				ProtocolV1.writePktLine(out, "shallow-info");
				for( String sha : new TreeSet<>(shallow) )
					ProtocolV1.writePktLine(out, "shallow " + sha);
				out.write("0001".getBytes(StandardCharsets.US_ASCII)); // delimiter between sections
			}
			ProtocolV1.writePktLine(out, "packfile");
			return ProtocolV1.encodePackResponse(out.toByteArray(), objects);
		}
		catch (Exception e)
		{
			throw new RuntimeException("Failed to generate fetch response", e);
		}
	}
}
