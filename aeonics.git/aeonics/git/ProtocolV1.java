package aeonics.git;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;

import aeonics.entity.Storage;
import aeonics.http.HttpException;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;

/**
 * Handles wire protocol requests and responses to map to Operations using Smart Http transport.
 */
public class ProtocolV1
{
	/**
	 * Encodes the advertised Git refs according to the Smart HTTP protocol, without shallow boundaries, HEAD branch
	 * or peeled lines.
	 *
	 * @param service the requested service ("git-upload-pack" or "git-receive-pack")
	 * @param refs the refs to advertise (ref name -> object SHA)
	 * @return the full packet-line encoded response
	 */
	public static byte[] encodeRefsResponse(String service, Map<String, String> refs)
	{
		return encodeRefsResponse(service, refs, Collections.emptySet(), null);
	}

	/**
	 * Encodes the refs advertisement of a repository that may be shallow. The upload service advertises the
	 * shallow boundaries so that the client records them, and the branch HEAD points to so that a clone checks
	 * out that branch, even before it has any commit. The receive service asks the client not to send
	 * a thin pack, whose delta bases could be objects that are no longer stored past the boundaries. No peeled line
	 * is listed: see {@link #encodeRefsResponse(String, Map, Map, Set, String)}.
	 *
	 * @param service the requested service ("git-upload-pack" or "git-receive-pack")
	 * @param refs the refs to advertise (ref name -> object SHA)
	 * @param shallow the shallow boundary commits of the repository
	 * @param headBranch the branch HEAD points to (e.g. {@code "main"}), or null
	 * @return the full packet-line encoded response
	 */
	public static byte[] encodeRefsResponse(String service, Map<String, String> refs, Set<String> shallow, String headBranch)
	{
		return encodeRefsResponse(service, refs, Collections.emptyMap(), shallow, headBranch);
	}

	/**
	 * Encodes the refs advertisement, the upload service following each ref to an annotated tag with its peeled line
	 * {@code <id> <ref>^{}}, as git does.
	 *
	 * @param service the requested service ("git-upload-pack" or "git-receive-pack")
	 * @param refs the refs to advertise (ref name -> object SHA)
	 * @param peeled the peeled id of each ref to an annotated tag (ref name -> SHA hex), see
	 *               {@link Operations#peeled(aeonics.entity.Storage.Type, String, Map)}
	 * @param shallow the shallow boundary commits of the repository
	 * @param headBranch the branch HEAD points to (e.g. {@code "main"}), or null
	 * @return the full packet-line encoded response
	 */
	public static byte[] encodeRefsResponse(String service, Map<String, String> refs, Map<String, String> peeled, Set<String> shallow, String headBranch)
	{
		try
		{
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			String capabilities = "";
			if( service.equals("git-upload-pack") )
				capabilities = "multi_ack_detailed no-done side-band-64k shallow "
					+ (headBranch == null ? "" : "symref=HEAD:refs/heads/" + headBranch + " ") + "agent=aeonics-git/1.0";
			else if( service.equals("git-receive-pack") )
				capabilities = "report-status delete-refs atomic side-band-64k " + (shallow.isEmpty() ? "" : "no-thin ") + "agent=aeonics-git/1.0";
			else
				throw new HttpException(400, "Invalid service request");

			writePktLine(out, "# service=" + service);
			writeFlush(out);

			boolean first = true;
			for (Map.Entry<String, String> entry : refs.entrySet())
			{
				String sha = entry.getValue();
				String name = entry.getKey();

				String line = first
					? sha + " " + name + "\0" + capabilities
					: sha + " " + name;

				writePktLine(out, line);
				first = false;
				if( service.equals("git-upload-pack") && peeled.containsKey(name) )
					writePktLine(out, peeled.get(name) + " " + name + "^{}");
			}

			// Empty repository: capabilities are carried by a placeholder ref
			if( first )
				writePktLine(out, "0000000000000000000000000000000000000000" + " capabilities^{}\0" + capabilities);

			if( service.equals("git-upload-pack") )
				for( String sha : new TreeSet<>(shallow) )
					writePktLine(out, "shallow " + sha);

			writeFlush(out);
			return out.toByteArray();
		}
		catch (IOException e)
		{
			throw new HttpException(500, "Failed to encode refs");
		}
	}

	/**
	 * Writes a pkt-line-encoded string and appends a "\n" character at the end.
	 * Do not use this method for side-band encoding.
	 *
	 * @param out the output stream
	 * @param line the line content (excluding length prefix)
	 */
	public static void writePktLine(OutputStream out, String line) throws IOException
	{
		byte[] bytes = (line+"\n").getBytes(StandardCharsets.UTF_8);
		writePktLine(out, bytes);
	}

	/**
	 * Writes a pkt-line-encoded string.
	 *
	 * @param out the output stream
	 * @param line the line content (excluding length prefix)
	 */
	private static void writePktLine(OutputStream out, byte[] line) throws IOException
	{
		if (line.length + 4 > 65520) throw new IOException("pkt-line exceeds maximum allowed size");
		out.write(String.format("%04x", line.length + 4).getBytes(StandardCharsets.US_ASCII));
		out.write(line);
	}

	/**
	 * Writes a flush-pkt ("0000").
	 *
	 * @param out the output stream
	 */
	public static void writeFlush(OutputStream out) throws IOException
	{
		out.write("0000".getBytes(StandardCharsets.US_ASCII));
	}

	/**
	 * Writes data on a side-band channel, split into frames of at most 65515 data bytes (4 length bytes, 1 band
	 * byte and the data make at most the 65520 bytes of a pkt-line).
	 *
	 * @param out the output stream
	 * @param band the side-band channel: 1 data, 2 progress, 3 fatal error
	 * @param data the data
	 * @throws IOException if the data cannot be written
	 */
	static void writeSideBand(OutputStream out, int band, byte[] data) throws IOException
	{
		for( int at = 0; at < data.length; at += 65515 )
		{
			int size = Math.min(65515, data.length - at);
			byte[] frame = new byte[size + 1];
			frame[0] = (byte) band;
			System.arraycopy(data, at, frame, 1, size);
			writePktLine(out, frame);
		}
	}

	/**
	 * Reads an object id of a request line: 40 hexadecimal digits in either case, read as the lowercase id.
	 *
	 * @param value the id as sent
	 * @return the lowercase id
	 * @throws HttpException 400 if the value is not 40 hexadecimal digits
	 */
	static String objectId(String value)
	{
		if( value.length() != 40 || !StringUtils.isHexa(value) ) throw new HttpException(400, "Invalid object id: " + value);
		return value.toLowerCase(Locale.ROOT);
	}

	/**
	 * Decodes a Git upload-pack request to extract the wants and haves.
	 *
	 * @param body request body, one char per byte
	 * @return a tuple with Set&lt;want&gt; and Set&lt;have&gt;
	 */
	public static Tuple<Set<String>, Set<String>> decodeUploadRequest(String body)
	{
		Set<String> wants = new LinkedHashSet<>();
		Set<String> haves = new LinkedHashSet<>();

		int i = 0;
		boolean firstLine = true;
		while( i < body.length() )
		{
			if( i + 4 > body.length() ) throw new HttpException(400, "Corrupted or invalid pack data header");
			int len = Integer.parseInt(body.substring(i, i + 4), 16);
			if( len == 0 ) { i += 4; continue; } // flush packet
			if( i + len > body.length() ) throw new HttpException(400, "Corrupted or invalid pack data length");

			String line = body.substring(i + 4, i + len).trim();
			if( line.startsWith("want ") )
			{
				int shaEnd = line.indexOf(' ', 5);
				if( shaEnd < 0 ) shaEnd = line.length();
				// always capture the SHA
				wants.add(objectId(line.substring(5, shaEnd)));

				// first line might include capabilities after the SHA
				if( firstLine )
				{
					String[] parts = line.split(" ");
					if( parts.length > 2 )
					{
						boolean hasNoDone = false;
						boolean hasSideBand = false;
						boolean hasMultiAck = false;

						for( int p = 2; p < parts.length; p++ )
						{
							if( parts[p].equals("no-done") ) hasNoDone = true;
							else if( parts[p].equals("side-band-64k") ) hasSideBand = true;
							else if( parts[p].equals("multi_ack_detailed") ) hasMultiAck = true;
						}

						if( !hasNoDone || !hasSideBand || !hasMultiAck )
							throw new HttpException(400, "Missing required capabilities: multi_ack_detailed no-done side-band-64k");
					}
					firstLine = false;
				}
			}
			else if( line.startsWith("have ") )
			{
				int shaEnd = line.indexOf(' ', 5);
				if( shaEnd < 0 ) shaEnd = line.length();
				haves.add(objectId(line.substring(5, shaEnd)));
			}
			else if( line.equals("done") )
			{
				// ignore; marks end of negotiation
			}

			i += len;
		}

		return Tuple.of(wants, haves);
	}

	/**
	 * Decodes the shallow related lines of a Git upload-pack request.
	 *
	 * @param body request body, one char per byte
	 * @return the shallow boundaries declared by the client, the requested depth (0 if none),
	 * and whether the client ended the negotiation with "done"
	 * @throws HttpException if the client requests a deepen mode other than a depth
	 */
	public static Triple<Set<String>, Integer, Boolean> decodeUploadShallow(String body)
	{
		Set<String> shallows = new LinkedHashSet<>();
		int depth = 0;
		boolean done = false;

		int i = 0;
		while( i + 4 <= body.length() )
		{
			int len = Integer.parseInt(body.substring(i, i + 4), 16);
			if( len == 0 ) { i += 4; continue; } // flush packet
			if( i + len > body.length() ) throw new HttpException(400, "Corrupted or invalid pack data length");

			String line = body.substring(i + 4, i + len).trim();
			if( line.startsWith("shallow ") )
				shallows.add(objectId(line.substring(8).trim()));
			else if( line.startsWith("deepen ") )
			{
				try { depth = Integer.parseInt(line.substring(7).trim()); }
				catch(NumberFormatException e) { throw new HttpException(400, "Invalid deepen line"); }
				if( depth <= 0 ) throw new HttpException(400, "Invalid deepen line");
			}
			else if( line.startsWith("deepen-") )
				throw new HttpException(400, "Unsupported shallow request: " + line);
			else if( line.equals("done") )
				done = true;

			i += len;
		}

		return Triple.of(shallows, depth, done);
	}

	/**
	 * Encodes a list of Git objects as a packfile upload response.
	 *
	 * @param result the list of Git objects (type, unwrapped content) and the sha of the matched "haves" (can be null)
	 * @return a full packfile wrapped in a side-band stream
	 */
	public static byte[] encodeUploadResponse(Tuple<String, List<Tuple<String, byte[]>>> result)
	{
		return encodeUploadResponse(result, null, true, false);
	}

	/**
	 * Encodes a list of Git objects as a packfile upload response, preceded by the shallow section
	 * that answers a client depth request.
	 *
	 * @param result the list of Git objects (type, unwrapped content) and the sha of the matched "haves" (can be null)
	 * @param shallow the boundary commits the client must record as shallow, or null if the client did not request a depth
	 * @param done whether the client ended the negotiation with "done"
	 * @param haves whether the request carried haves to acknowledge
	 * @return a full packfile wrapped in a side-band stream, or only the shallow section and acknowledgments
	 * for a depth request that is still negotiating
	 */
	public static byte[] encodeUploadResponse(Tuple<String, List<Tuple<String, byte[]>>> result, Set<String> shallow, boolean done, boolean haves)
	{
		try
		{
			String match = result.a;

			ByteArrayOutputStream prefix = new ByteArrayOutputStream();
			if( shallow != null )
			{
				for( String sha : new TreeSet<>(shallow) )
					writePktLine(prefix, "shallow " + sha);
				writeFlush(prefix);

				// over stateless http, a depth request first negotiates the shallow list on its own (no haves, nothing
				// to acknowledge), then each round of haves is acknowledged, the packfile only follows "done"
				if( !done )
				{
					if( haves )
					{
						if( match != null ) writePktLine(prefix, "ACK " + match + " common");
						writePktLine(prefix, "NAK");
					}
					return prefix.toByteArray();
				}
			}
			if( match != null )
			{
				writePktLine(prefix, "ACK " + match + " ready");
				writePktLine(prefix, "ACK " + match);
			}
			else
				writePktLine(prefix, "NAK");

			return encodePackResponse(prefix.toByteArray(), result.b);
		}
		catch(Exception e)
		{
			throw new RuntimeException("Failed to generate upload-pack response", e);
		}
	}

	/**
	 * A byte buffer that exposes its backing array, so that the packfile can be framed without copying it first.
	 */
	private static class PackBuffer extends ByteArrayOutputStream
	{
		byte[] buffer() { return buf; }
	}

	/**
	 * Encodes a list of Git objects as a packfile wrapped in side-band-64k, shared by both protocol versions.
	 * <p>
	 * The response is the prefix, then the packfile in band 1 frames, then a flush-pkt. The packfile is
	 * the {@code PACK} signature, version 2, the object count, each object as a variable-length
	 * type+size header followed by its zlib-compressed content, and a SHA-1 trailer.
	 *
	 * @param prefix the pkt-lines to send before the packfile
	 * @param objects the Git objects (type, unwrapped content)
	 * @return the full response bytes
	 * @throws Exception if an object type is not supported or the packfile cannot be written
	 */
	static byte[] encodePackResponse(byte[] prefix, List<Tuple<String, byte[]>> objects) throws Exception
	{
		PackBuffer pack = new PackBuffer();
		// the checksum is computed while writing so that the packfile is never copied to hash it
		MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
		Deflater deflater = new Deflater();

		try( DataOutputStream out = new DataOutputStream(new DigestOutputStream(pack, sha1)) )
		{
			// Write packfile header
			out.writeBytes("PACK");				// 4-byte signature
			out.writeInt(2);					   // version 2
			out.writeInt(objects.size());		  // number of objects

			for( Tuple<String, byte[]> obj : objects )
			{
				String type = obj.a;
				byte[] content = obj.b;
				int typeCode;

				switch (type)
				{
					case "commit": typeCode = 1; break;
					case "tree":   typeCode = 2; break;
					case "blob":   typeCode = 3; break;
					case "tag":	typeCode = 4; break;
					default: throw new IllegalArgumentException("Unsupported object type: " + type);
				}

				// Write object header: variable-length encoding
				int size = content.length;
				int first = (typeCode << 4) | (size & 0x0F);
				size >>>= 4;
				if (size == 0)
					out.writeByte(first);
				else
				{
					out.writeByte(first | 0x80);
					while (true)
					{
						int next = size & 0x7F;
						size >>>= 7;
						if (size == 0)
						{
							out.writeByte(next);
							break;
						}
						out.writeByte(next | 0x80);
					}
				}

				// Compress content (zlib deflate) straight into the packfile.
				// finish() rather than close() so that the packfile stream and the shared deflater stay open.
				deflater.reset();
				DeflaterOutputStream zip = new DeflaterOutputStream(out, deflater, 8192);
				zip.write(content);
				zip.finish();
			}
		}
		finally
		{
			deflater.end();
		}

		// Trailer: SHA-1 of entire packfile
		pack.write(sha1.digest());

		// ======================== START RESPONSE
		// frame the packfile directly into a response of the exact size
		final int MAX_PAYLOAD = 65515;
		int length = pack.size();
		int frames = (length + MAX_PAYLOAD - 1) / MAX_PAYLOAD;
		byte[] response = new byte[prefix.length + frames * 5 + length + 4];
		System.arraycopy(prefix, 0, response, 0, prefix.length);
		int pos = prefix.length;

		byte[] packed = pack.buffer();
		for( int off = 0; off < length; off += MAX_PAYLOAD )
		{
			int n = Math.min(MAX_PAYLOAD, length - off);

			// pkt-line length = 4 + 1(band) + n
			byte[] lenHex = String.format("%04x", 4 + 1 + n).getBytes(StandardCharsets.US_ASCII);
			System.arraycopy(lenHex, 0, response, pos, 4);
			response[pos + 4] = 0x01; // band 1 = pack data
			System.arraycopy(packed, off, response, pos + 5, n);
			pos += 5 + n;
		}

		// flush-pkt
		byte[] flush = "0000".getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(flush, 0, response, pos, 4);
		return response;
	}

	/**
	 * Decodes a receive-pack request from a Git client.
	 *
	 * @param data The raw byte array of the request body.
	 * @param store the storage backend for resolving REF_DELTA base objects
	 * @param root the root path of the bare Git repository
	 * @return Tuple of (refs, objects), where refs maps ref name -> (oldSha, newSha), and objects are (type, content)
	 * @throws IllegalArgumentException if deltas or invalid data is found
	 */
	public static Tuple<Map<String, Tuple<String, String>>, List<Tuple<String, byte[]>>> decodeReceiveRequest(byte[] data, Storage.Type store, String root)
	{
		Map<String, Tuple<String, String>> refs = new HashMap<>();
		Map<Integer, Tuple<String, byte[]>> objects = new HashMap<>();
		Map<String, Tuple<String, byte[]>> objectsBySha = new HashMap<>();
		int pos = 0;

		// === 1. Decode pkt-lines (refs)
		while( true )
		{
			if( pos + 4 > data.length ) throw new IllegalArgumentException("Unexpected end of pkt-line");
			int len = Integer.parseInt(new String(data, pos, 4, StandardCharsets.US_ASCII), 16);
			pos += 4;
			if( len == 0 ) break; // flush-pkt
			if( pos + len - 4 > data.length ) throw new IllegalArgumentException("Incomplete pkt-line");

			String line = new String(data, pos, len - 4, StandardCharsets.UTF_8);
			pos += len - 4;

			// a shallow pusher declares its boundaries first, its partial history is accepted as is
			if( line.startsWith("shallow ") ) continue;

			String[] parts = line.split("\0", 2);

			// check capabilities
			if( parts.length == 2 && (!parts[1].contains("report-status") || !parts[1].contains("side-band-64k")) )
				throw new RuntimeException("Client must support 'report-status' and 'side-band-64k' capabilities");

			String[] tokens = parts[0].trim().split(" ");
			if( tokens.length == 3 )
			{
				if( refs.containsKey(tokens[2]) ) throw new IllegalArgumentException("Ref updated twice: " + tokens[2]);
				refs.put(tokens[2], Tuple.of(objectId(tokens[0]), objectId(tokens[1])));
			}
			else
				throw new RuntimeException("Malformed pkt-line");
		}

		// === 2. Check PACK header
		// A push that only deletes refs carries no pack at all
		if( pos == data.length && !refs.isEmpty() && refs.values().stream().allMatch(r -> "0000000000000000000000000000000000000000".equals(r.b)) )
			return Tuple.of(refs, List.of());

		int packStart = pos;
		if( pos + 12 > data.length ||
			data[pos] != 'P' || data[pos+1] != 'A' || data[pos+2] != 'C' || data[pos+3] != 'K' )
			throw new IllegalArgumentException("Missing PACK header");

		int version = ((data[pos+4] & 0xFF) << 24) | ((data[pos+5] & 0xFF) << 16) | ((data[pos+6] & 0xFF) << 8) | (data[pos+7] & 0xFF);
		int count = ((data[pos+8] & 0xFF) << 24) | ((data[pos+9] & 0xFF) << 16) | ((data[pos+10] & 0xFF) << 8) | (data[pos+11] & 0xFF);
		pos += 12;

		if( version != 2 )
			throw new IllegalArgumentException("Unsupported Git packfile version: " + version);
		if( count < 0 )
			throw new IllegalArgumentException("Invalid object count: " + Integer.toUnsignedString(count));

		// === 3. Extract objects
		for( int i = 0; i < count; i++ )
		{
			int startOfObject = pos - 1; // needed for OFS deltas
			int b = data[pos++] & 0xFF;
			int type = (b >> 4) & 0x07;

			// the declared size of the object (of the delta data for a delta), refused before inflating when too large
			long size = b & 0x0F;
			int shift = 4;
			while ((b & 0x80) != 0)
			{
				b = data[pos++] & 0xFF;
				if( shift > 56 ) throw new IllegalArgumentException("Invalid object size");
				size |= (long) (b & 0x7F) << shift;
				shift += 7;
			}
			if( size > Git.objectLimit() )
				throw new IllegalArgumentException("Object too large: " + size + " bytes, the limit is " + Git.objectLimit());

			Tuple<String, byte[]> deltaBaseObject = null;
			if( type == 6 )
			{
				// this is OFS_DELTA
				int c = data[pos++] & 0xFF;
				int offset = c & 0x7F;
				while( (c & 0x80) != 0 )
				{
					c = data[pos++] & 0xFF;
					offset = ((offset + 1) << 7) | (c & 0x7F);
				}
				int baseOffset = startOfObject - offset;
				deltaBaseObject = objects.get(baseOffset);
			}
			else if( type == 7 )
			{
				String baseSha = Bare.sha2hex(data, pos);
				pos += 20;
				deltaBaseObject = objectsBySha.get(baseSha);
				if( deltaBaseObject == null )
					deltaBaseObject = Bare.object(store, root, baseSha);
				if( deltaBaseObject == null )
					throw new IllegalArgumentException("REF_DELTA base object not found: " + baseSha);
			}

			int compressedStart = pos;

			Inflater inf = new Inflater();
			try {
				inf.setInput(data, compressedStart, data.length - compressedStart);

				ByteArrayOutputStream bos = new ByteArrayOutputStream();
				byte[] out = new byte[4096];

				while( !inf.finished() )
				{
					int n = inf.inflate(out);
					if( n > 0 ) bos.write(out, 0, n);
					else if( inf.needsInput() )
						throw new IllegalArgumentException("truncated deflate stream");
					else if( inf.needsDictionary() )
						throw new IllegalArgumentException("deflate stream with a preset dictionary");
					if( bos.size() > size )
						throw new IllegalArgumentException("Object larger than its declared size of " + size + " bytes");
				}
				if( bos.size() != size )
					throw new IllegalArgumentException("Object size mismatch: declared " + size + ", got " + bos.size());

				pos = compressedStart + inf.getTotalIn();   // exact end of this object->s deflate

				String typeStr = null;
				switch(type)
				{
					case 1: typeStr = "commit"; break;
					case 2: typeStr = "tree"; break;
					case 3: typeStr = "blob"; break;
					case 4: typeStr = "tag"; break;
					case 6:
					case 7:
					{
						typeStr = deltaBaseObject.a;
						byte[] resolved = delta(bos.toByteArray(), deltaBaseObject.b);
						bos.reset();
						bos.write(resolved);
						break;
					}
					default: throw new IllegalArgumentException("Unsupported object type: " + type);
				}

				Tuple<String, byte[]> obj = Tuple.of(typeStr, bos.toByteArray());
				objects.put(startOfObject, obj);
				try
				{
					MessageDigest sha = MessageDigest.getInstance("SHA-1");
					byte[] header = (typeStr + " " + obj.b.length + "\0").getBytes(StandardCharsets.UTF_8);
					sha.update(header);
					sha.update(obj.b);
					objectsBySha.put(Bare.sha2hex(sha.digest()), obj);
				}
				catch(java.security.NoSuchAlgorithmException x) { /* SHA-1 always available */ }
			}
			catch(Exception e)
			{
				throw new IllegalArgumentException("Failed to inflate object: " + e.getMessage(), e);
			}
			finally
			{
				// release the native zlib stream now rather than whenever the GC gets to it
				inf.end();
			}
		}

		// === 4. Validate packfile checksum
		if( pos + 20 <= data.length )
		{
			try
			{
				MessageDigest md = MessageDigest.getInstance("SHA-1");
				md.update(data, packStart, pos - packStart);
				byte[] computed = md.digest();
				for( int j = 0; j < 20; j++ )
				{
					if( computed[j] != data[pos + j] )
						throw new IllegalArgumentException("Packfile checksum mismatch");
				}
				pos += 20;
			}
			catch( java.security.NoSuchAlgorithmException e )
			{
				throw new RuntimeException("SHA-1 not available", e);
			}
		}

		List<Tuple<String, byte[]>> resolved = List.copyOf(objects.values());
		return Tuple.of(refs, resolved);
	}

	/**
	 * Encodes a list of Git refs status as a packfile receive response: the message on band 2, the report-status
	 * pkt-lines on band 1, each split into side-band frames of at most 65515 bytes.
	 *
	 * @param refs the list of refs
	 * @param message custom success message
	 * @return a full receive response
	 */
	public static byte[] encodeReceiveResponse(Map<String, Tuple<String, String>> refs, String message)
	{
		if( message == null || message.isEmpty() ) message = "Complete.\n";
		if( !message.endsWith("\n") ) message += "\n";

		try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
		{
			// the message on band 2, shown by the client as remote output
			writeSideBand(out, 2, message.getBytes(StandardCharsets.UTF_8));

			// the status on band 1: its own pkt-lines, ending with their flush
			try( ByteArrayOutputStream status = new ByteArrayOutputStream() )
			{
				writePktLine(status, "unpack ok");
				for( String ref : refs.keySet() )
					writePktLine(status, "ok " + ref);
				writeFlush(status);
				writeSideBand(out, 1, status.toByteArray());
			}

			writeFlush(out);

			return out.toByteArray();
		}
		catch (IOException e)
		{
			throw new RuntimeException("Failed to encode Git receive response", e);
		}
	}

	/**
	 * Encodes an error response for git-receive-pack using side-band-64k (band 3).
	 *
	 * @param message the error message to send to the client (exceptions such as NullPointerException have none)
	 * @return encoded error response
	 */
	public static byte[] encodeReceiveError(String message)
	{
		if( message == null || message.isEmpty() ) message = "Push failed.";
		if( !message.endsWith("\n") ) message += "\n";

		try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
		{
			// band 3 = fatal error
			writeSideBand(out, 3, message.getBytes(StandardCharsets.UTF_8));
			writeFlush(out);
			return out.toByteArray();
		}
		catch (IOException e)
		{
			throw new RuntimeException("Failed to encode Git error response", e);
		}
	}

	/**
	 * Apply deltas to the specified base object
	 *
	 * @param deltas the input stream containing the deltas
	 * @param base the base object on which deltas should be applied
	 * @return the reconstructed file
	 */
	private static byte[] delta(byte[] deltas, byte[] base) throws IOException
	{
		int pos = 0;

		// first check the base size
		long baseSize = 0;
		int shift = 0;
		while (true)
		{
			int b = deltas[pos++] & 0xFF;
			if( shift > 56 ) throw new IOException("Invalid base size");
			baseSize |= (long)(b & 0x7F) << shift;
			if ((b & 0x80) == 0) break;
			shift += 7;
		}
		if( baseSize != base.length ) throw new IOException("Base size mismatch");

		// read the result size for later, refused when too large
		long resultSize = 0;
		shift = 0;
		while (true) {
			int b = deltas[pos++] & 0xFF;
			if( shift > 56 ) throw new IOException("Invalid result size");
			resultSize |= (long)(b & 0x7F) << shift;
			if ((b & 0x80) == 0) break;
			shift += 7;
		}
		if( resultSize > Git.objectLimit() )
			throw new IOException("Delta result too large: " + resultSize + " bytes, the limit is " + Git.objectLimit());

		// now apply deltas
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		while( pos < deltas.length )
		{
			int opcode = deltas[pos++] & 0xFF;
			if ((opcode & 0x80) != 0)
			{
				// Copy from base
				long offset = 0;
				int size = 0;

				if ((opcode & 0x01) != 0) offset |= (deltas[pos++] & 0xFF);
				if ((opcode & 0x02) != 0) offset |= (deltas[pos++] & 0xFF) << 8;
				if ((opcode & 0x04) != 0) offset |= (deltas[pos++] & 0xFF) << 16;
				if ((opcode & 0x08) != 0) offset |= (deltas[pos++] & 0xFFL) << 24;

				if ((opcode & 0x10) != 0) size |= (deltas[pos++] & 0xFF);
				if ((opcode & 0x20) != 0) size |= (deltas[pos++] & 0xFF) << 8;
				if ((opcode & 0x40) != 0) size |= (deltas[pos++] & 0xFF) << 16;

				if (size == 0) size = 0x10000;

				if (offset + size > base.length)
					throw new IOException("Copy exceeds base length");
				if (out.size() + size > resultSize)
					throw new IOException("Result size mismatch");

				out.write(base, (int) offset, size);
			}
			else
			{
				if (pos + opcode > deltas.length)
					throw new IOException("Unexpected EOF in literal insert");
				if (out.size() + opcode > resultSize)
					throw new IOException("Result size mismatch");

				out.write(deltas, pos, opcode);
				pos += opcode;
			}
		}

		// check the result size
		if( out.size() != resultSize ) throw new IOException("Result size mismatch");

		return out.toByteArray();
	}
}
