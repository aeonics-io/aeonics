package aeonics.git;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import aeonics.entity.Storage;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Quadruple;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;

/**
 * A bare repository contains no working directory and consists only of Git's internal data:
 * <ul>
 *   <li><b>HEAD</b> - points to the default branch (e.g. {@code refs/heads/main}). It only changes when that branch is
 *       renamed, and it may name a branch that does not exist (unborn, or removed).</li>
 *   <li><b>objects/</b> - stores all Git objects: blobs (files), trees (directories), and commits.</li>
 *   <li><b>refs/</b> - contains named references to objects:
 *	 <ul>
 *	   <li>{@code refs/heads/} - branches (points to a commit object)</li>
 *	   <li>{@code refs/tags/} - tags (points to a tag or commit object)</li>
 *	 </ul>
 *   </li>
 * </ul>
 * <p>All data is content-addressed using SHA-1 object IDs. Commits reference trees, which reference blobs,
 * forming the full repository history and file structure.</p>
 *
 * <p>Object details</p>
 * <ul>
 *	<li><b>blob</b>: the complete file content</li>
 *	<li><b>tree</b>: points to blob objects (files in that directory), and other tree objects (subdirectories), and includes metadata</li>
 *	<li><b>commit</b>: one tree object, optional parent commit objects, and includes metadata</li>
 *	<li><b>tag</b>: points to a commit object and includes metadata</li>
 * </ul>
 */
public class Bare
{
	private static final Set<String> objectTypes = Set.of("blob", "tree", "commit", "tag");

	public static class TreeEntry
	{
		public String mode;
		public String name;
		public String sha;

		TreeEntry(String mode, String name, String sha)
		{
			this.mode = mode;
			this.name = name;
			this.sha = sha;
		}

		boolean isDir() { return mode.endsWith("40000"); }
	}

	/**
	 * Returns the list of branches in a bare Git repository, names holding a slash ({@code feature/foo}) included.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @return the sorted branch names
	 */
	public static List<String> branches(Storage.Type store, String root)
	{
		return refNames(store, Storage.normalize(root) + "/refs/heads");
	}

	/**
	 * Returns the list of tags in a bare Git repository, names holding a slash included.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @return the sorted tag names
	 */
	public static List<String> tags(Storage.Type store, String root)
	{
		return refNames(store, Storage.normalize(root) + "/refs/tags");
	}

	/**
	 * Lists the refs stored below a namespace folder, at any depth, as names relative to it.
	 *
	 * @param store the storage backend
	 * @param path the namespace folder ({@code <root>/refs/heads} or {@code <root>/refs/tags})
	 * @return the sorted names
	 */
	private static List<String> refNames(Storage.Type store, String path)
	{
		return store.list(path).stream()
			.filter(file -> isBelow(path, file))
			.map(file -> Storage.relativize(path, file))
			.sorted()
			.collect(Collectors.toList());
	}

	/**
	 * Tells whether a path listed by the store is strictly below a folder, on a segment boundary.
	 *
	 * @param folder the folder
	 * @param path the listed path
	 * @return true if the path is below the folder
	 */
	private static boolean isBelow(String folder, String path)
	{
		String relative = Storage.relativize(folder, path);
		return !relative.isEmpty() && !relative.equals(Storage.normalize(path));
	}

	/**
	 * Fetches a Git object content from the repository.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param type the Git object type ("blob", "tree", "commit", "tag")
	 * @param sha the SHA-1 object ID (40-character hex string)
	 * @return the raw unwrapped content, or null if the object is not found
	 */
	public static byte[] content(Storage.Type store, String root, String type, String sha)
	{
		if( type == null || !objectTypes.contains(type) )
			throw new IllegalArgumentException("Invalid object type: " + type);

		Tuple<String, byte[]> match = object(store, root, sha);
		if( match == null ) return null;

		if( !match.a.equals(type) )
			throw new IllegalArgumentException("Object type mismatch: expected " + type + ", found " + match.a);

		return match.b;
	}

	/**
	 * Fetches a Git object from the repository.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param sha the SHA-1 object ID (40-character hex string)
	 * @return a tuple with the object type and the raw unwrapped content, or null if the object is not found
	 */
	public static Tuple<String, byte[]> object(Storage.Type store, String root, String sha)
	{
		if( sha == null || sha.length() != 40 || !StringUtils.isHexa(sha) )
			throw new IllegalArgumentException("Invalid hash: " + sha);
		sha = sha.toLowerCase(Locale.ROOT);

		String path = sha2path(root, sha);

		byte[] zipped = store.get(path);
		if( zipped == null ) return null;

		try( InputStream raw = new InflaterInputStream(new ByteArrayInputStream(zipped)) )
		{
			ByteArrayOutputStream tmp = new ByteArrayOutputStream();
			int b;
			while( (b = raw.read()) != -1 && b != 0 )
			{
				// "<type> <size>": the longest type and a size of at most 19 digits
				if( tmp.size() >= 26 ) throw new IllegalArgumentException("Invalid object header");
				tmp.write(b);
			}

			String header = new String(tmp.toByteArray(), StandardCharsets.UTF_8);
			String[] parts = header.split(" ");
			String type = parts[0];
			if( !objectTypes.contains(type) )
				throw new IllegalArgumentException("Invalid object type: " + type);

			long size = Long.parseLong(parts[1]);
			// a stored object is read whatever the current limit: only its own header bounds it
			if( size < 0 || size > Integer.MAX_VALUE - 8 )
				throw new IllegalArgumentException("Invalid object size: " + size);
			byte[] body = raw.readNBytes((int) size);
			if( body.length != size || raw.read() != -1 )
				throw new IllegalArgumentException("Object size mismatch: expected " + size);

			return Tuple.of(type, body);
		}
		catch(IllegalArgumentException e) { throw e; }
		catch(Exception e)
		{
			throw new RuntimeException(e.getMessage(), e);
		}
	}

	/**
	 * Lists all files and directories at the specified ref point (branch/tag).
	 * All paths are absolute path starting with "/".
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the list of all entries. Directories are suffixed by "/" character. A branch without any commit yet,
	 * as in a new repository, holds no entry: the list is empty.
	 */
	public static List<String> list(Storage.Type store, String root, String ref)
	{
		String tree = latestTree(store, root, ref);
		if( tree == null ) return new ArrayList<>();

		List<String> list = new ArrayList<>();
		list.addAll(listRecursive(store, root, tree, null).keySet());
		return list;
	}

	/**
	 * Finds the sha of the first tree of the specified branch/tag
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the sha of the root tree object, or null if the branch has no commit yet
	 * @throws IllegalArgumentException if the ref is neither a branch nor a tag of the repository
	 */
	public static String latestTree(Storage.Type store, String root, String ref)
	{
		String sha = latestCommit(store, root, ref);
		if( sha == null ) return null;
		return commitTree(store, root, sha);
	}

	/**
	 * Finds the sha of the latest commit of the specified branch/tag
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the sha of the latest commit, or null if the branch has no commit yet
	 * @throws IllegalArgumentException if the ref is neither a branch nor a tag of the repository
	 */
	public static String latestCommit(Storage.Type store, String root, String ref)
	{
		root = Storage.normalize(root);
		if( ref == null || ref.isBlank() ) ref = Git.headBranch(store.getString(root + "/HEAD"));
		else Git.refName(ref);

		String sha = store.getString(root + "/refs/heads/" + ref);
		if( sha == null ) sha = store.getString(root + "/refs/tags/" + ref);
		if( sha == null ) throw new IllegalArgumentException("Invalid ref: " + ref);
		if( sha.length() != 40 || !StringUtils.isHexa(sha) ) throw new IllegalArgumentException("Invalid ref sha: " + sha);
		sha = sha.toLowerCase(Locale.ROOT);
		if( sha.equals("0000000000000000000000000000000000000000") ) return null;

		// find the first commit it points to, peeling annotated tags (a tag may point to another tag)
		Tuple<String, byte[]> obj = object(store, root, sha);
		if( obj == null ) throw new IllegalArgumentException("Git object not found: " + sha);
		while( obj.a.equals("tag") )
		{
			String tag = new String(obj.b, StandardCharsets.ISO_8859_1);
			String target = null;
			for( String line : tag.split("\n") )
			{
				if( line.startsWith("object ") )
				{
					target = line.substring(7).trim();
					break;
				}
			}
			if( target == null ) throw new IllegalArgumentException("Invalid tag object: " + sha);
			sha = target;
			obj = object(store, root, sha);
			if( obj == null ) throw new IllegalArgumentException("Git object not found: " + sha);
		}
		if( !obj.a.equals("commit") )
			throw new IllegalArgumentException("Ref does not point to a commit (found type: " + obj.a + ")");

		return sha;
	}

	/**
	 * Returns a recursive map of all directories and files with associated sha, starting from a tree sha.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param sha the recursion starting point tree sha
	 * @param prefix the path prefix of the current directory
	 * @return a recursive map of all directories and files with associated sha. Directories are suffixed with the '/' character.
	 */
	public static Map<String, String> listRecursive(Storage.Type store, String root, String sha, String prefix)
	{
		Tuple<String, byte[]> obj = object(store, root, sha);
		if( obj == null || !obj.a.equals("tree") )
			throw new IllegalArgumentException("Invalid tree object: " + sha);
		if( prefix == null || prefix.isBlank() ) prefix = "";

		Map<String, String> entries = new HashMap<>();

		for( TreeEntry te : decodeTree(obj.b) )
		{
			String path = prefix + "/" + te.name;
			if( te.isDir() )
			{
				entries.put(path + "/", te.sha);
				entries.putAll(listRecursive(store, root, te.sha, path));
			}
			else if( te.mode.startsWith("10") )
				entries.put(path, te.sha);
		}

		return entries;
	}

	/**
	 * Resolves the SHA of a file at the given path inside the specified branch or tag.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the file path to resolve
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the SHA of the blob, or null if not found or not a file
	 */
	public static String findFile(Storage.Type store, String root, String path, String ref)
	{
		TreeEntry entry = findEntry(store, root, path, ref);
		if( entry == null || !entry.mode.startsWith("10") ) return null;
		return entry.sha;
	}

	/**
	 * Resolves the SHA of a folder and return the matching tree object
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the folder path to resolve
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the SHA of the tree, or null if not found or not a folder
	 */
	public static String findFolder(Storage.Type store, String root, String path, String ref)
	{
		TreeEntry entry = findEntry(store, root, path, ref);
		if( entry == null || !entry.isDir() ) return null;
		return entry.sha;
	}

	/**
	 * Resolves the SHA of an entry and return the matching TreeEntry (mode, name, sha)
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the folder path to resolve
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the TreeEntry, or null if not found
	 */
	public static TreeEntry findEntry(Storage.Type store, String root, String path, String ref)
	{
		path = Storage.normalize(path);

		String treeSha = latestTree(store, root, ref);
		if( treeSha == null ) return null;

		byte[] treeData = content(store, root, "tree", treeSha);
		if( treeData == null ) return null;

		LinkedList<String> parts = new LinkedList<>();
		for( String s : StringUtils.split(path, "/") ) parts.add(s);

		while( !parts.isEmpty() )
		{
			String target = parts.removeFirst();
			List<TreeEntry> entries = decodeTree(treeData);

			boolean matched = false;
			for( TreeEntry te : entries )
			{
				if( !target.equals(te.name) ) continue;
				if( parts.isEmpty() ) return te;

				if( !te.isDir() ) return null;

				treeData = content(store, root, "tree", te.sha);
				if( treeData == null ) throw new IllegalArgumentException("Corrupted tree: entry not a tree");
				matched = true;
				break;
			}
			if( !matched ) return null;
		}

		return null;
	}

	/**
	 * Fetches a file content as it is at the head
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the file path
	 * @return the file content or null if the file does not exist
	 */
	public static byte[] file(Storage.Type store, String root, String path) { return file(store, root, path, null); }

	/**
	 * Fetches a file content as it was at the specified ref point (branch/tag)
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the file path
	 * @param ref the branch or tag name. It must be a valid branch or tag name. If null, the git HEAD is used.
	 * @return the file content or null if the file does not exist
	 */
	public static byte[] file(Storage.Type store, String root, String path, String ref)
	{
		String sha = findFile(store, root, path, ref);
		if( sha == null ) return null;

		return content(store, root, "blob", sha);
	}

	/**
	 * Writes a Git object (blob, tree, commit, or tag) to the repository.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param type the Git object type ("blob", "tree", "commit", "tag")
	 * @param content the raw unwrapped content (not including header)
	 * @return the SHA-1 object ID (40-character hex string)
	 */
	public static String object(Storage.Type store, String root, String type, byte[] content)
	{
		synchronized(store)
		{
			if( type == null || !objectTypes.contains(type) )
				throw new IllegalArgumentException("Invalid object type: " + type);

			if( content == null ) content = new byte[0];
			if( content.length > Git.objectLimit() )
				throw new IllegalArgumentException("Object too large: " + content.length + " bytes, the limit is " + Git.objectLimit());

			try
			{
				MessageDigest sha = MessageDigest.getInstance("SHA-1");
				ByteArrayOutputStream zipped = new ByteArrayOutputStream();

				try( OutputStream zip = new DeflaterOutputStream(zipped) )
				{
					// Digest and compress header
					byte[] header = (type + " " + content.length + "\0").getBytes(StandardCharsets.UTF_8);
					sha.update(header);
					zip.write(header);

					// Digest and compress content
					sha.update(content);
					zip.write(content);
				}

				String shahex = sha2hex(sha.digest());
				String path = sha2path(root, shahex);

				// the store is trusted: an object already stored under its id is kept as it is
				if( !store.containsEntry(path) )
					store.put(path, zipped.toByteArray());

				return shahex;
			}
			catch(Exception e)
			{
				throw new RuntimeException(e.getMessage(), e);
			}
		}
	}

	static String sha2path(String root, String sha)
	{
		String dir = sha.substring(0, 2);
		String file = sha.substring(2);
		String path = root + "/objects/" + dir + "/" + file;

		return path;
	}

	private static final char[] hexArray = "0123456789abcdef".toCharArray();
	static String sha2hex(byte[] sha) { return sha2hex(sha, 0); }
	static String sha2hex(byte[] sha, int offset)
	{
		if( sha.length - offset < 20 ) throw new IllegalArgumentException("Invalid raw SHA");
		char[] hexChars = new char[40];
		for( int i = 0; i < 20; i++ )
		{
			int v = sha[offset + i] & 0xFF;
			hexChars[i * 2] = hexArray[v >>> 4];
			hexChars[i * 2 + 1] = hexArray[v & 0x0F];
		}
		return new String(hexChars);
	}

	/**
	 * Refuses a new ref that would be both a file and a folder in the store: refs already exist below its name,
	 * or one of its parent folders is already a ref (e.g. {@code feature} and {@code feature/foo}).
	 *
	 * @param store the storage backend
	 * @param root the normalized root path of the bare Git repository
	 * @param prefix the ref namespace, {@code "refs/heads/"} or {@code "refs/tags/"}
	 * @param name the valid branch or tag name, without the namespace
	 * @throws IllegalArgumentException if the ref conflicts with an existing ref
	 */
	static void refConflict(Storage.Type store, String root, String prefix, String name)
	{
		refConflict(store, root, prefix, name, Collections.emptySet());
	}

	/**
	 * Refuses a new ref that would be both a file and a folder in the store, ignoring the refs about to be deleted
	 * in the same operation (a push deleting {@code a} and creating {@code a/b}, a rename from {@code a} to
	 * {@code a/b}). Only refs count: an empty folder is no conflict.
	 *
	 * @param store the storage backend
	 * @param root the normalized root path of the bare Git repository
	 * @param prefix the ref namespace, {@code "refs/heads/"} or {@code "refs/tags/"}
	 * @param name the valid branch or tag name, without the namespace
	 * @param deleted the full names of the refs deleted in the same operation ({@code refs/heads/a})
	 * @throws IllegalArgumentException if the ref conflicts with an existing ref
	 */
	static void refConflict(Storage.Type store, String root, String prefix, String name, Set<String> deleted)
	{
		String path = root + "/" + prefix + name;
		for( String below : store.list(path) )
			if( isBelow(path, below) && !deleted.contains(Storage.relativize(root, below)) )
				throw new IllegalArgumentException("Ref " + prefix + name + " conflicts with the refs below it");
		for( int i = name.indexOf('/'); i > 0; i = name.indexOf('/', i + 1) )
		{
			String parent = prefix + name.substring(0, i);
			if( store.containsEntry(root + "/" + parent) && !deleted.contains(parent) )
				throw new IllegalArgumentException("Ref " + prefix + name + " conflicts with ref " + parent);
		}
	}

	/**
	 * Writes a ref. An empty folder left at its place (by a deletion that could not clean it up) is removed first:
	 * a file cannot be written over a folder.
	 *
	 * @param store the storage backend
	 * @param root the normalized root path of the bare Git repository
	 * @param ref the full ref name ({@code refs/heads/a})
	 * @param sha the id the ref holds
	 */
	static void writeRef(Storage.Type store, String root, String ref, String sha)
	{
		String path = root + "/" + ref;
		if( store.containsPath(path) && store.list(path).isEmpty() ) store.remove(path);
		store.put(path, sha);
	}

	/**
	 * Deletes a ref, then the folders of its name it leaves empty, up to its namespace: a ref name holding a slash is
	 * a folder in a file store, and an empty folder left behind would take the place of a later ref of that name.
	 *
	 * @param store the storage backend
	 * @param root the normalized root path of the bare Git repository
	 * @param ref the full ref name ({@code refs/heads/a/b})
	 */
	static void deleteRef(Storage.Type store, String root, String ref)
	{
		// the removal is recursive: never remove a folder of refs
		if( !store.containsEntry(root + "/" + ref) ) return;
		store.remove(root + "/" + ref);
		for( int i = ref.lastIndexOf('/'); i > 0; i = ref.lastIndexOf('/', i - 1) )
		{
			String parent = ref.substring(0, i);
			if( parent.equals("refs/heads") || parent.equals("refs/tags") ) break;
			if( !store.containsPath(root + "/" + parent) || !store.list(root + "/" + parent).isEmpty() ) break;
			store.remove(root + "/" + parent);
		}
	}

	/**
	 * Creates a new branch pointing to the head.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the name of the new branch to create
	 */
	public static void createBranch(Storage.Type store, String root, String name) { createBranch(store, root, name, null); }

	/**
	 * Creates a new branch pointing to the latest commit of the specified reference,
	 * or to HEAD if no reference is provided.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the name of the new branch to create
	 * @param ref the source branch or tag name (null to use HEAD)
	 */
	public static void createBranch(Storage.Type store, String root, String name, String ref)
	{
		root = Storage.normalize(root);
		Git.refName(name);
		synchronized(store)
		{
			if( store.containsEntry(root + "/refs/heads/" + name) )
				throw new IllegalArgumentException("Duplicate branch name");
			if( store.containsEntry(root + "/refs/tags/" + name) )
				throw new IllegalArgumentException("Tag already exists with this name. Branch name must be unique.");
			refConflict(store, root, "refs/heads/", name);

			String sha = latestCommit(store, root, ref);
			if( sha == null ) sha = "0000000000000000000000000000000000000000";
			writeRef(store, root, "refs/heads/" + name, sha);
		}
	}

	/**
	 * Creates a new tag pointing to the head.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the name of the new tag to create
	 */
	public static void createTag(Storage.Type store, String root, String name) { createTag(store, root, name, null); }

	/**
	 * Creates a new tag pointing to the latest commit of the specified reference,
	 * or to HEAD if no reference is provided.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the name of the new tag to create
	 * @param ref the source branch or tag name (null to use HEAD)
	 */
	public static void createTag(Storage.Type store, String root, String name, String ref)
	{
		root = Storage.normalize(root);
		Git.refName(name);
		synchronized(store)
		{
			if( store.containsEntry(root + "/refs/tags/" + name) )
				throw new IllegalArgumentException("Duplicate tag name");
			if( store.containsEntry(root + "/refs/heads/" + name) )
				throw new IllegalArgumentException("Branch already exists with this name. Tag name must be unique.");
			refConflict(store, root, "refs/tags/", name);

			String sha = latestCommit(store, root, ref);
			if( sha == null ) throw new IllegalArgumentException("Nothing to tag. Commit something first.");
			writeRef(store, root, "refs/tags/" + name, sha);
		}
	}

	/**
	 * Renames a branch. When HEAD names that branch, HEAD follows it, as {@code git branch -m} does.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param oldName the current branch name
	 * @param newName the new branch name
	 * @throws IllegalArgumentException if a name is invalid, the branch does not exist or the new name is taken
	 * @throws IllegalStateException if HEAD is not a symbolic ref to a branch (nothing is renamed)
	 */
	public static void renameBranch(Storage.Type store, String root, String oldName, String newName)
	{
		String base = Storage.normalize(root);
		synchronized(store)
		{
			boolean head = Git.headBranch(store.getString(base + "/HEAD")).equals(oldName);
			renameRef(store, base, "refs/heads/", "refs/tags/", oldName, newName);
			if( head ) store.put(base + "/HEAD", "ref: refs/heads/" + newName + "\n");
		}
	}

	/**
	 * Renames a tag.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param oldName the current tag name
	 * @param newName the new tag name
	 */
	public static void renameTag(Storage.Type store, String root, String oldName, String newName)
	{
		renameRef(store, Storage.normalize(root), "refs/tags/", "refs/heads/", oldName, newName);
	}

	/**
	 * Renames a ref within its namespace, keeping the id it holds as is (an annotated tag stays the tag object).
	 * The old ref is deleted before the new one is written, so a rename from {@code a} to {@code a/b} works; it is
	 * written back when the new one cannot be. Renaming a ref to its own name changes nothing.
	 *
	 * @param store the storage backend
	 * @param root the normalized root path of the bare Git repository
	 * @param prefix the namespace of the ref
	 * @param other the other namespace, whose names must stay distinct
	 * @param oldName the current name
	 * @param newName the new name
	 */
	private static void renameRef(Storage.Type store, String root, String prefix, String other, String oldName, String newName)
	{
		Git.refName(oldName);
		Git.refName(newName);
		synchronized(store)
		{
			String from = prefix + oldName;
			if( !store.containsEntry(root + "/" + from) )
				throw new IllegalArgumentException("Invalid ref: " + oldName);
			if( oldName.equals(newName) ) return;
			if( store.containsEntry(root + "/" + prefix + newName) )
				throw new IllegalArgumentException("Duplicate name: " + newName);
			if( store.containsEntry(root + "/" + other + newName) )
				throw new IllegalArgumentException("A branch and a tag cannot share the name " + newName);
			refConflict(store, root, prefix, newName, Set.of(from));

			String sha = store.getString(root + "/" + from).trim();
			try
			{
				deleteRef(store, root, from);
				writeRef(store, root, prefix + newName, sha);
			}
			catch(RuntimeException e)
			{
				try { if( !store.containsEntry(root + "/" + from) ) writeRef(store, root, from, sha); }
				catch(RuntimeException x) { e.addSuppressed(x); }
				throw e;
			}
		}
	}

	/**
	 * Removes a branch.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the branch name
	 */
	public static void removeBranch(Storage.Type store, String root, String name)
	{
		root = Storage.normalize(root);
		Git.refName(name);
		synchronized(store)
		{
			deleteRef(store, root, "refs/heads/" + name);
		}
	}

	/**
	 * Removes a tag.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param name the tag name
	 */
	public static void removeTag(Storage.Type store, String root, String name)
	{
		root = Storage.normalize(root);
		Git.refName(name);
		synchronized(store)
		{
			deleteRef(store, root, "refs/tags/" + name);
		}
	}

	/**
	 * Creates a new commit in the specified branch (or HEAD) for the specified file.
	 * If the file already exists, its content is updated (its mode is kept), else it is created with the missing
	 * directories.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param path the file path
	 * @param content the file content
	 * @param author the author attributions
	 * @param message the commit message
	 * @param branch the target branch (null or empty implies HEAD)
	 * @throws IllegalArgumentException if the path is empty or holds an invalid name, is an existing directory, or
	 * lies under an existing file (nothing is committed)
	 */
	public static void createFile(Storage.Type store, String root, String path, byte[] content, String author, String message, String branch)
	{
		synchronized(store)
		{
			List<String> parts = pathParts(path);
			String latestTreeSha = latestTree(store, root, branch);
			String blob = object(store, root, "blob", content);
			String tree = putEntry(store, root, latestTreeSha, parts, 0, new TreeEntry("100644", parts.get(parts.size() - 1), blob), true);
			commit(store, root, tree, author, message, branch);
		}
	}

	/**
	 * Creates a new commit with the specified tree for the specified branch (or HEAD).
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param treeSha the new tree sha
	 * @param author the author attributions
	 * @param message the commit message
	 * @param branch the target branch (null or empty implies HEAD)
	 */
	public static void commit(Storage.Type store, String root, String treeSha, String author, String message, String branch)
	{
		root = Storage.normalize(root);

		// sanitize author
		if( author != null ) author = author.trim();
		if( author == null || author.isBlank() )
			author = "System <system@local>";
		if( author.indexOf('<') <= 0 || author.indexOf('<') != author.lastIndexOf('<') ||
			author.indexOf('>') < 0  || author.indexOf('>') != author.lastIndexOf('>') ||
			author.indexOf('>') < author.indexOf('<') ||  author.indexOf('>') != (author.length() - 1))
			throw new IllegalStateException("Invalid commit author");
		// a line break would inject a commit header line: refuse every control character (C0, DEL and C1)
		for( int i = 0; i < author.length(); i++ )
			if( Character.isISOControl(author.charAt(i)) )
				throw new IllegalStateException("Invalid commit author");

		synchronized(store)
		{
			String latestCommitSha = latestCommit(store, root, branch);

			// Build commit with the new tree
			StringBuilder commitStr = new StringBuilder();
			commitStr.append("tree ").append(treeSha).append("\n");
			if( latestCommitSha != null )
				commitStr.append("parent ").append(latestCommitSha).append("\n");

			String timestamp = Long.toString(System.currentTimeMillis() / 1000L);
			String timezone = "+0000";
			if( message == null || message.isBlank() ) message = "autocommit";

			commitStr.append("author ").append(author).append(" ").append(timestamp).append(" ").append(timezone).append("\n");
			commitStr.append("committer ").append(author).append(" ").append(timestamp).append(" ").append(timezone).append("\n");
			commitStr.append("\n");
			commitStr.append(message).append("\n");

			String commitSha = object(store, root, "commit", commitStr.toString().getBytes(StandardCharsets.UTF_8));

			// Update branch ref
			if( branch == null || branch.isBlank() )
				branch = Git.headBranch(store.getString(root + "/HEAD"));

			store.put(root + "/refs/heads/" + branch, commitSha);
		}
	}

	/**
	 * Returns the shallow boundary commits of the repository. A boundary commit is stored but its parents
	 * are not, so history walks must treat it as a root commit.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @return the boundary commit shas, empty if the repository has its complete history
	 */
	public static Set<String> shallow(Storage.Type store, String root)
	{
		Set<String> commits = new HashSet<>();
		String content = store.getString(root + "/shallow");
		if( content == null ) return commits;

		for( String line : content.split("\n") )
		{
			line = line.trim();
			if( line.matches("[a-f0-9]{40}") ) commits.add(line);
		}
		return commits;
	}

	/**
	 * Replaces the shallow boundary commits of the repository.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param commits the boundary commit shas, the shallow file is removed if empty
	 */
	static void shallow(Storage.Type store, String root, Set<String> commits)
	{
		if( commits.isEmpty() )
		{
			store.remove(root + "/shallow");
			return;
		}

		StringBuilder content = new StringBuilder();
		commits.stream().sorted().forEach(sha -> content.append(sha).append('\n'));
		store.put(root + "/shallow", content.toString());
	}

	/**
	 * Checks if a commit SHA is an ancestor (down the history) of the provided commit SHA.
	 * This can be used to check the validity of the chain.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ancestor the old SHA
	 * @param descendant the new SHA
	 * @return true if the chain is complete
	 */
	static boolean isAncestor(Storage.Type store, String root, String ancestor, String descendant) { return isAncestor(store, root, ancestor, descendant, Collections.emptyList()); }

	/**
	 * Checks if a commit SHA is an ancestor (down the history) of the provided commit SHA.
	 * This can be used to check the validity of the chain.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ancestor the old SHA
	 * @param descendant the new SHA
	 * @param objects the list of temporary objects (not written) to include in the ancestor lookup
	 * @return true if the chain is complete
	 */
	static boolean isAncestor(Storage.Type store, String root, String ancestor, String descendant, List<Tuple<String, byte[]>> objects)
	{
		Deque<String> queue = new ArrayDeque<>();
		Set<String> visited = new HashSet<>();
		queue.add(descendant);

		while( !queue.isEmpty() )
		{
			String sha = queue.poll();
			if( !visited.add(sha) ) continue;
			if( sha.equals(ancestor) ) return true;

			Tuple<String, byte[]> obj = object(store, root, sha);

			// if not present, then lookup in local objects
			if( obj == null )
			{
				try
				{
					MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
					for( Tuple<String, byte[]> object : objects )
					{
						if( !"commit".equals(object.a) ) continue;
						sha1.update((object.a + " " + object.b.length + "\0").getBytes());
						sha1.update(object.b);
						if( sha.equals(sha2hex(sha1.digest())) )
						{
							obj = object;
							break;
						}
					}
				}
				catch(Exception e)
				{
					throw new RuntimeException("Hash computation failed", e);
				}
			}

			if( obj == null || !"commit".equals(obj.a) ) continue;

			queue.addAll(parseCommitHeaders(obj.b).b);
		}

		return false;
	}

	/**
	 * Splits a path into its names, each checked as a tree entry name (see {@link #checkEntryName(byte[])}) and as
	 * text that has a UTF-8 form.
	 *
	 * @param path the path
	 * @return the names, at least one
	 * @throws IllegalArgumentException if the path is empty or holds an invalid name
	 */
	private static List<String> pathParts(String path)
	{
		path = Storage.normalize(path);
		if( path == null || path.isEmpty() ) throw new IllegalArgumentException("Invalid path: empty");
		List<String> parts = new ArrayList<>();
		CharsetEncoder utf8 = StandardCharsets.UTF_8.newEncoder();
		for( String name : StringUtils.split(path, "/") )
		{
			// strict: a lone surrogate has no UTF-8 form, a lenient encoder would write '?' instead
			try
			{
				ByteBuffer encoded = utf8.encode(CharBuffer.wrap(name));
				byte[] bytes = new byte[encoded.remaining()];
				encoded.get(bytes);
				checkEntryName(bytes);
			}
			catch(CharacterCodingException e) { throw new IllegalArgumentException("Invalid path: a name is not valid text"); }
			checkStorableName(name);
			parts.add(name);
		}
		return parts;
	}

	/**
	 * Writes the trees along a path with the given entry at its end, creating the missing directories. A directory
	 * on the way that is a file, or a file entry over a directory, is refused.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param treeSha the tree at this level, or null for a new directory
	 * @param parts the names of the path
	 * @param index the position of this level in the path
	 * @param entry the entry to place at the end of the path
	 * @param replace whether an existing file at the end of the path is replaced (its mode kept); otherwise any
	 * existing entry there is refused
	 * @return the id of the new tree at this level
	 * @throws IllegalArgumentException if the path cannot hold the entry
	 */
	private static String putEntry(Storage.Type store, String root, String treeSha, List<String> parts, int index, TreeEntry entry, boolean replace)
	{
		List<TreeEntry> entries = treeSha == null ? new ArrayList<>() : decodeTree(content(store, root, "tree", treeSha));
		String name = parts.get(index);
		int i = findEntryIndex(entries, name);

		if( index == parts.size() - 1 )
		{
			if( i < 0 ) entries.add(entry);
			else if( !replace ) throw new IllegalArgumentException("Path already exists: /" + String.join("/", parts));
			else if( entries.get(i).isDir() || entry.isDir() ) throw new IllegalArgumentException("Path is a directory: /" + String.join("/", parts));
			else entries.get(i).sha = entry.sha;
		}
		else if( i < 0 )
			entries.add(new TreeEntry("40000", name, putEntry(store, root, null, parts, index + 1, entry, replace)));
		else if( !entries.get(i).isDir() )
			throw new IllegalArgumentException("Path lies under a file: /" + String.join("/", parts.subList(0, index + 1)));
		else
			entries.get(i).sha = putEntry(store, root, entries.get(i).sha, parts, index + 1, entry, replace);

		return writeTree(store, root, entries);
	}

	/**
	 * Writes the trees along a path without the entry at its end, removing the directories it leaves empty, as git
	 * keeps no empty directory.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param treeSha the tree at this level
	 * @param parts the names of the path
	 * @param index the position of this level in the path
	 * @return the id of the new tree at this level, the same id when the path does not exist, or null when the tree
	 * is left empty
	 */
	private static String removeEntry(Storage.Type store, String root, String treeSha, List<String> parts, int index)
	{
		List<TreeEntry> entries = decodeTree(content(store, root, "tree", treeSha));
		int i = findEntryIndex(entries, parts.get(index));
		if( i < 0 ) return treeSha;

		if( index == parts.size() - 1 ) entries.remove(i);
		else
		{
			if( !entries.get(i).isDir() ) return treeSha;
			String child = removeEntry(store, root, entries.get(i).sha, parts, index + 1);
			if( entries.get(i).sha.equals(child) ) return treeSha;
			if( child == null ) entries.remove(i);
			else entries.get(i).sha = child;
		}

		return entries.isEmpty() ? null : writeTree(store, root, entries);
	}

	/**
	 * Decodes the content of the binary tree format, with the {@code git fsck} checks on entry names and order: every
	 * entry name is valid (see {@link #checkEntryName(byte[])}), no entry points to the null id, no two entries share
	 * a name, and the entries are sorted by name bytes, a directory comparing as its name followed by {@code /}. Every
	 * name is valid UTF-8, is read as the text it encodes, and is one a storage path holds as it is (see
	 * {@link #checkStorableName(String)}). A name is shown escaped in an error message (see {@link #shown(String)}).
	 *
	 * @param data the tree binary content (inflated, without header)
	 * @return the list of entries in the tree.
	 * @throws IllegalArgumentException if the tree is truncated or malformed, or fails one of the checks
	 */
	static List<TreeEntry> decodeTree(byte[] data)
	{
		LinkedList<TreeEntry> entries = new LinkedList<>();
		Set<String> names = new HashSet<>();
		CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
		byte[] previous = null;
		boolean previousDir = false;

		int i = 0, mark = 0;
		while( i < data.length )
		{
			// =========== PARSE FILE MODE
			mark = i;
			while( i < data.length && data[i] != ' ' ) i++;
			if( i >= data.length ) throw new IllegalArgumentException("Corrupted tree object");
			String mode = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
			if( !mode.equals("100644") && !mode.equals("100755") && !mode.equals("40000") )
				throw new IllegalArgumentException("Illegal tree object mode: " + mode);
			i++; // skip space

			// =========== PARSE FILE NAME
			mark = i;
			while( i < data.length && data[i] != 0 ) i++;
			if( i >= data.length ) throw new IllegalArgumentException("Corrupted tree object");
			byte[] name = Arrays.copyOfRange(data, mark, i);
			checkEntryName(name);
			String entryName;
			try { entryName = utf8.decode(ByteBuffer.wrap(name)).toString(); }
			catch(CharacterCodingException e) { throw new IllegalArgumentException("Tree entry name is not UTF-8"); }
			checkStorableName(entryName);
			i++; // skip \0

			// =========== PARSE FILE SHA
			if( i + 20 > data.length) throw new IllegalArgumentException("Corrupted tree object");
			String sha = sha2hex(data, i);
			if( sha.equals("0000000000000000000000000000000000000000") )
				throw new IllegalArgumentException("Tree entry pointing to the null id: " + shown(entryName));
			i += 20;

			// =========== CHECK ORDER: by name bytes, a directory comparing as its name followed by '/'
			boolean dir = mode.equals("40000");
			if( !names.add(entryName) )
				throw new IllegalArgumentException("Duplicate tree entry name: " + shown(entryName));
			if( previous != null && compareEntries(previous, previousDir, name, dir) > 0 )
				throw new IllegalArgumentException("Tree entries are not sorted: " + shown(entryName));
			previous = name;
			previousDir = dir;

			entries.add(new TreeEntry(mode, entryName, sha));
		}

		return entries;
	}

	/**
	 * Refuses a tree entry name that git refuses: an empty name, a name longer than 4096 bytes, {@code .}, {@code ..},
	 * a name holding {@code /}, and any name a file system may resolve to {@code .git} (on Windows, see
	 * {@link #isNtfsDotGit(byte[])}; on macOS, once the code points it ignores are removed). Names that only start
	 * with {@code .git}, such as {@code .gitignore}, are valid.
	 *
	 * @param name the raw entry name
	 * @throws IllegalArgumentException if the name is refused
	 */
	private static void checkEntryName(byte[] name)
	{
		// each raw byte as one char, so that a name that is not text is shown byte by byte
		String text = shown(new String(name, StandardCharsets.ISO_8859_1));
		if( name.length == 0 ) throw new IllegalArgumentException("Empty tree entry name");
		if( name.length > 4096 ) throw new IllegalArgumentException("Tree entry name longer than 4096 bytes");
		if( text.equals(".") || text.equals("..") ) throw new IllegalArgumentException("Illegal tree entry name: " + text);
		if( text.indexOf('/') >= 0 ) throw new IllegalArgumentException("Illegal tree entry name: " + text);
		if( isNtfsDotGit(name) || SpecialNames.isHfsDot(name, "git") ) throw new IllegalArgumentException("Illegal tree entry name: " + text);
	}

	/**
	 * Refuses a tree entry name that a storage path cannot hold as it is: a name the storage path rule refuses (a
	 * character that is not printable text) or changes (a backslash, which a storage path reads as a separator, or a
	 * blank name). Such a name is refused as git refuses an illegal name, so that every stored entry can be read
	 * and written through the storage.
	 *
	 * @param name the decoded entry name
	 * @throws IllegalArgumentException if the name is refused
	 */
	private static void checkStorableName(String name)
	{
		String stored;
		try { stored = Storage.normalize(name); }
		catch(IllegalArgumentException e) { stored = null; }
		if( !name.equals(stored) ) throw new IllegalArgumentException("Illegal tree entry name: " + shown(name));
	}
	
	/**
	 * Returns a tree entry name as shown in an error message, never written as is to the client: printable ASCII is
	 * kept, a backslash is doubled, and every other char is written as a Java escape: a backslash, {@code u} and
	 * its four hex digits.
	 *
	 * @param name the name
	 * @return the printable ASCII text of the name
	 */
	private static String shown(String name)
	{
		StringBuilder shown = new StringBuilder();
		for( char c : name.toCharArray() )
		{
			if( c == '\\' ) shown.append("\\\\");
			else if( c >= 0x20 && c < 0x7F ) shown.append(c);
			else shown.append(String.format("\\u%04X", (int) c));
		}
		return shown.toString();
	}

	/**
	 * Compares two tree entries in the git tree order: by name bytes, a directory comparing as its name followed by
	 * {@code /}.
	 *
	 * @param a the first name
	 * @param aDir whether the first entry is a directory
	 * @param b the second name
	 * @param bDir whether the second entry is a directory
	 * @return a negative number, zero or a positive number as the first entry sorts before, with or after the second
	 */
	private static int compareEntries(byte[] a, boolean aDir, byte[] b, boolean bDir)
	{
		int len = Math.min(a.length, b.length);
		for( int k = 0; k < len; k++ )
			if( a[k] != b[k] ) return (a[k] & 0xFF) - (b[k] & 0xFF);
		int ca = len < a.length ? a[len] & 0xFF : (aDir ? '/' : 0);
		int cb = len < b.length ? b[len] & 0xFF : (bDir ? '/' : 0);
		return ca - cb;
	}

	/**
	 * Tells whether Windows may resolve a name to {@code .git}, as git checks it: {@code .git} or its short name
	 * {@code git~1}, in any case, followed only by spaces and dots up to the end or an alternate stream marker
	 * {@code :}. A {@code /} is refused before this check; a name holding a backslash, which Windows also reads as a
	 * separator, is refused on its own by the storage path rule that every caller applies after this check.
	 *
	 * @param name the raw entry name
	 * @return true if the name resolves to {@code .git} on Windows
	 */
	private static boolean isNtfsDotGit(byte[] name)
	{
		String text = new String(name, StandardCharsets.ISO_8859_1);
		int skip;
		if( text.regionMatches(true, 0, ".git", 0, 4) ) skip = 4;
		else if( text.regionMatches(true, 0, "git~1", 0, 5) ) skip = 5;
		else return false;

		int end = text.indexOf(':', skip);
		if( end < 0 ) end = text.length();
		for( int k = skip; k < end; k++ )
			if( text.charAt(k) != ' ' && text.charAt(k) != '.' ) return false;
		return true;
	}

	/**
	 * Reads the next UTF-8 code point that HFS+ does not ignore.
	 *
	 * @param name the raw name
	 * @param pos the read position, moved past the code point
	 * @return the code point, or 0 at the end of the name or on an invalid sequence
	 */
	static int nextHfsChar(byte[] name, int[] pos)
	{
		while( pos[0] < name.length )
		{
			int b = name[pos[0]] & 0xFF;
			int length = b < 0x80 ? 1 : (b & 0xE0) == 0xC0 ? 2 : (b & 0xF0) == 0xE0 ? 3 : (b & 0xF8) == 0xF0 ? 4 : 0;
			if( length == 0 || pos[0] + length > name.length ) return 0;
			int c = length == 1 ? b : b & (0xFF >> (length + 1));
			for( int k = 1; k < length; k++ )
			{
				int next = name[pos[0] + k] & 0xFF;
				if( (next & 0xC0) != 0x80 ) return 0;
				c = (c << 6) | (next & 0x3F);
			}
			// the sequences git refuses as invalid: overlong forms, surrogates, beyond U+10FFFF, U+FFFE and U+FFFF
			if( (length == 2 && c < 0x80) || (length == 3 && c < 0x800) || (length == 4 && c < 0x10000)
				|| (c >= 0xD800 && c <= 0xDFFF) || c > 0x10FFFF || c == 0xFFFE || c == 0xFFFF )
				return 0;
			pos[0] += length;
			if( (c >= 0x200C && c <= 0x200F) || (c >= 0x202A && c <= 0x202E) || (c >= 0x206A && c <= 0x206F) || c == 0xFEFF )
				continue;
			return c;
		}
		return 0;
	}

	/**
	 * Parses a commit object's header to extract the tree SHA and parent SHAs.
	 * @param commitData the raw commit object bytes
	 * @return a Tuple of (treeSha, list of parentShas)
	 */
	static Tuple<String, List<String>> parseCommitHeaders(byte[] commitData)
	{
		String tree = null;
		List<String> parents = new ArrayList<>();
		for( String line : new String(commitData, StandardCharsets.UTF_8).split("\n") )
		{
			if( line.startsWith("tree ") ) tree = line.substring(5).trim();
			else if( line.startsWith("parent ") ) parents.add(line.substring(7).trim());
			// the headers end at the first empty line: a continuation line of a header (a signature) starts with a space
			else if( line.isEmpty() ) break;
		}
		return Tuple.of(tree, parents);
	}

	/**
	 * Encodes entries into binary tree format
	 *
	 * @param entries the tree entries
	 * @return the binary tree content (inflated, without header)
	 */
	private static byte[] encodeTree(List<TreeEntry> entries)
	{
		// git order: by the UTF-8 bytes of the names, a directory comparing as its name followed by '/'
		entries.sort((a, b) -> compareEntries(a.name.getBytes(StandardCharsets.UTF_8), a.isDir(), b.name.getBytes(StandardCharsets.UTF_8), b.isDir()));

		ByteArrayOutputStream data = new ByteArrayOutputStream();
		try
		{
			for (TreeEntry entry : entries)
			{
				data.write((entry.mode + " " + entry.name).getBytes(StandardCharsets.UTF_8));
				data.write(0);
				for (int i = 0; i < 40; i += 2)
					data.write(Integer.parseInt(entry.sha.substring(i, i + 2), 16));
			}
		}
		catch(Exception e) { throw new RuntimeException(e); }

		return data.toByteArray();
	}

	/**
	 * Encodes tree entries and writes them as a git tree object.
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param entries the tree entries (sorted automatically by encodeTree)
	 * @return the SHA of the new tree object
	 */
	private static String writeTree(Storage.Type store, String root, List<TreeEntry> entries)
	{
		return object(store, root, "tree", encodeTree(entries));
	}

	private static int findEntryIndex(List<TreeEntry> entries, String name)
	{
		for( int i = 0; i < entries.size(); i++ )
			if( entries.get(i).name.equals(name) ) return i;
		return -1;
	}

	/**
	 * Removes a file or folder from the specified branch (or HEAD) and creates a new commit reflecting the deletion,
	 * without the directories it leaves empty.
	 * If the path does not exist (a parent directory is missing or is a file), this is a no-op (no commit is made).
	 *
	 * @param store   the storage backend
	 * @param root    the root path of the bare Git repository
	 * @param path    the file or folder path to remove
	 * @param author  the author attributions
	 * @param message the commit message
	 * @param branch  the target branch (null or empty implies HEAD)
	 */
	public static void remove(Storage.Type store, String root, String path, String author, String message, String branch)
	{
		synchronized (store)
		{
			path = Storage.normalize(path);
			if( path == null || path.isBlank() ) return;

			String latestTreeSha = latestTree(store, root, branch);
			if( latestTreeSha == null ) return; // unborn branch: nothing to remove

			List<String> parts = List.of(StringUtils.split(path, "/"));
			String tree = removeEntry(store, root, latestTreeSha, parts, 0);
			if( latestTreeSha.equals(tree) ) return; // path not found -> no-op
			if( tree == null ) tree = writeTree(store, root, new ArrayList<>());
			commit(store, root, tree, author, message, branch);
		}
	}


	/**
	 * Renames (moves) an existing file or folder within the same branch, creating a new commit. The missing
	 * directories of the destination are created, and the directories the source leaves empty are removed.
	 *
	 * @param store   storage backend
	 * @param root    bare repo root
	 * @param oldPath current path (file or folder)
	 * @param newPath destination path (must not exist)
	 * @param author  author
	 * @param message commit message
	 * @param branch  target branch (null/empty => HEAD)
	 * @throws IllegalArgumentException if the source does not exist, the destination exists, lies inside the source,
	 * lies under a file or holds an invalid name (nothing is committed)
	 */
	public static void rename(Storage.Type store, String root, String oldPath, String newPath, String author, String message, String branch)
	{
		synchronized (store)
		{
			oldPath = Storage.normalize(oldPath);
			newPath = Storage.normalize(newPath);
			List<String> from = pathParts(oldPath);
			List<String> to = pathParts(newPath);
			if( oldPath.equals(newPath) && findEntry(store, root, oldPath, branch) != null ) return;
			if( newPath.startsWith(oldPath + "/") )
				throw new IllegalArgumentException("Destination lies inside the source: " + newPath);

			String latestTreeSha = latestTree(store, root, branch);
			TreeEntry source = findEntry(store, root, oldPath, branch);
			if( source == null ) throw new IllegalArgumentException("Source not found: " + oldPath);
			if( findEntry(store, root, newPath, branch) != null ) throw new IllegalArgumentException("Destination already exists: " + newPath);

			String tree = removeEntry(store, root, latestTreeSha, from, 0);
			tree = putEntry(store, root, tree, to, 0, new TreeEntry(source.mode, to.get(to.size() - 1), source.sha), false);
			commit(store, root, tree, author, message, branch);
		}
	}

	/**
	 * Returns the list of affected files between two commits.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param base the reference commit to walk back to (excluded)
	 * @param head the reference commit to consider changes from (included)
	 * @return the list of affected files (path, previous content, new content). If the same file was modified multiple times, only the content closest to the head is considered. If a file was deleted, the content is null.
	 */
	public static Set<Triple<String, byte[], byte[]>> affectedFiles(Storage.Type store, String root, String base, String head)
	{
		// A zero sha base is a ref creation (everything is new), a zero sha head is a ref deletion (everything is removed)
		String newTree = (head == null || "0000000000000000000000000000000000000000".equals(head)) ? null : commitTree(store, root, head);
		String oldTree = (base == null || "0000000000000000000000000000000000000000".equals(base)) ? null : commitTree(store, root, base);
		return diffTrees(store, root, newTree, oldTree, "");
	}

	/**
	 * Returns the sha of the tree object referenced in a commit
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param commit the sha of the commit
	 * @return the sha of the tree object
	 */
	static String commitTree(Storage.Type store, String root, String commit)
	{
		Tuple<String, byte[]> c = object(store, root, commit);
		if( c == null || !"commit".equals(c.a) )
			throw new IllegalArgumentException("Invalid commit: " + commit);
		String tree = parseCommitHeaders(c.b).a;
		if( tree == null ) throw new IllegalStateException("No tree in commit: " + commit);
		return tree;
	}

	/**
	 * Returns the difference between two trees
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param newTreeSha the most recent tree
	 * @param oldTreeSha the oldest tree
	 * @param prefix the path prefix of the current directory
	 * @return the list of modified files (path, previous content, new content). If a file was deleted, the new content is null.
	 */
	static Set<Triple<String, byte[], byte[]>> diffTrees(Storage.Type store, String root, String newTreeSha, String oldTreeSha, String prefix)
	{
		if( prefix == null || prefix.isBlank() ) prefix = "";

		Map<String, String> newEntries = (newTreeSha == null ? Collections.emptyMap() : listRecursive(store, root, newTreeSha, prefix));
		Map<String, String> oldEntries = (oldTreeSha == null ? Collections.emptyMap() : listRecursive(store, root, oldTreeSha, prefix));

		Set<Triple<String, byte[], byte[]>> diff = new HashSet<>();
		Set<String> allPaths = new HashSet<>();
		allPaths.addAll(newEntries.keySet());
		allPaths.addAll(oldEntries.keySet());

		for( String path : allPaths )
		{
			if( path.endsWith("/") ) continue;

			String newSha = newEntries.get(path);
			String oldSha = oldEntries.get(path);

			if( Objects.equals(newSha, oldSha) ) continue;

			byte[] oldBlob = (oldSha == null ? null : content(store, root, "blob", oldSha));
			if( newSha != null )
			{
				// new or modified file
				byte[] newBlob = content(store, root, "blob", newSha);
				diff.add(Triple.of(path, oldBlob, newBlob));
			}
			else
			{
				// deleted file
				diff.add(Triple.of(path, oldBlob, null));
			}
		}

		return diff;
	}

	/**
	 * Returns the history of all modifications of the specified file path, newest first
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ref the branch or tag to start from
	 * @param path the path to inspect
	 * @return the list of commits (author, date, message, sha)
	 */
	public static List<Quadruple<String, Long, String, String>> history(Storage.Type store, String root, String ref, String path) throws Exception
	{
		return history(store, root, ref, path, 0);
	}

	/**
	 * Returns the most recent modifications of the specified file path, newest first: the commits are visited by
	 * commit time, as git log does, and the walk stops once the limit is reached
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param ref the branch or tag to start from
	 * @param path the path to inspect
	 * @param limit the maximum number of modifications to return, no limit when 0 or less
	 * @return the list of commits (author, date, message, sha)
	 */
	public static List<Quadruple<String, Long, String, String>> history(Storage.Type store, String root, String ref, String path, int limit) throws Exception
	{
		if( path == null || path.isBlank() || path.endsWith("/") )
			throw new IllegalArgumentException("Invalid path: " + path);

		Set<String> seenCommits = new HashSet<>();
		List<Quadruple<String, Long, String, String>> result = new ArrayList<>();
		// the commits to visit, the most recent first (ties by sha, so that the order is stable)
		PriorityQueue<Tuple<Long, String>> queue = new PriorityQueue<>((x, y) -> x.a.equals(y.a) ? x.b.compareTo(y.b) : Long.compare(y.a, x.a));

		String sha = latestCommit(store, root, ref);
		if( sha == null ) throw new IllegalArgumentException("Invalid ref: " + ref);

		// history ends at the shallow boundary, the parents of those commits are not stored
		Set<String> boundary = shallow(store, root);

		queue.add(Tuple.of(commitTime(store, root, sha), sha));

		while( !queue.isEmpty() )
		{
			sha = queue.poll().b;
			if( !seenCommits.add(sha) ) continue;

			// fetch the commit object
			Tuple<String, byte[]> commitObj = object(store, root, sha);
			if( commitObj == null || !"commit".equals(commitObj.a) ) continue;

			// parse the referenced 'tree' and 'parent' commits
			Tuple<String, List<String>> headers = parseCommitHeaders(commitObj.b);
			String tree = headers.a;
			List<String> parents = headers.b;

			// if no parent, it's the root commit
			String parentTree = null;
			if( boundary.contains(sha) )
				parents = Collections.emptyList();
			else if( !parents.isEmpty() )
			{
				// get the parent tree to compare against
				Tuple<String, byte[]> parentCommit = object(store, root, parents.get(0));
				if( parentCommit == null || !"commit".equals(parentCommit.a) ) throw new IllegalStateException("Invalid parent commit. Repository likely corrupted.");
				parentTree = parseCommitHeaders(parentCommit.b).a;
			}

			MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
			for( Triple<String, byte[], byte[]> affected : diffTrees(store, root, tree, parentTree, "") )
			{
				if( !affected.a.equals(path) ) continue;

				Quadruple<String, Long, String, String> entry = Quadruple.of(null, null, null, null);

				StringBuilder msgBuilder = new StringBuilder();
				boolean inMessage = false;
				String[] lines = new String(commitObj.b, StandardCharsets.UTF_8).split("\n");
				for( String line : lines )
				{
					if( inMessage ) msgBuilder.append(line).append("\n");
					else if( line.startsWith("author ") )
					{
						// example: author John Doe <john@example.com> 1722783600 +0200
						String[] tokens = line.substring(7).trim().split(" ");
						if( tokens.length >= 3 )
						{
							entry.a = String.join(" ", Arrays.copyOf(tokens, tokens.length - 2));
							entry.b = Long.parseLong(tokens[tokens.length - 2]) * 1000;
						}
					}
					// the message starts after the first empty line: a continuation line of a header (a signature) starts with a space
					else if( line.isEmpty() ) inMessage = true;
				}
				entry.c = msgBuilder.toString().trim();

				if( affected.c == null ) // file deleted
					entry.d = "";
				else
				{
					sha1.update(("blob " + affected.c.length + "\0").getBytes(StandardCharsets.UTF_8));
					entry.d = sha2hex(sha1.digest(affected.c));
				}

				result.add(entry);
				if( limit > 0 && result.size() >= limit ) return result;
			}

			for( String parent : parents )
				if( !seenCommits.contains(parent) ) queue.add(Tuple.of(commitTime(store, root, parent), parent));
		}

		return result;
	}

	/**
	 * Returns the committer time of a commit, 0 when the commit is not stored or has no committer line
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param sha the commit sha
	 * @return the committer time in seconds
	 */
	private static long commitTime(Storage.Type store, String root, String sha) throws Exception
	{
		Tuple<String, byte[]> commit = object(store, root, sha);
		if( commit == null || !"commit".equals(commit.a) ) return 0L;
		for( String line : new String(commit.b, StandardCharsets.UTF_8).split("\n") )
		{
			// the headers end at the first empty line: a continuation line of a header (a signature) starts with a space
			if( line.isEmpty() ) break;
			if( !line.startsWith("committer ") ) continue;
			// example: committer John Doe <john@example.com> 1722783600 +0200
			String[] tokens = line.trim().split(" ");
			try { return tokens.length >= 3 ? Long.parseLong(tokens[tokens.length - 2]) : 0L; }
			catch(NumberFormatException e) { return 0L; }
		}
		return 0L;
	}
}
