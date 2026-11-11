package aeonics.git;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import aeonics.entity.Storage;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;

/**
 * Represents higher order operations.
 *
 * <ul>
 *   <li><b>init</b>: create a new bare repository with an initial commit</li>
 *   <li><b>refs</b>: returns current refs</li>
 *   <li><b>push</b>: the client pushes data to us</li>
 *   <li><b>pull</b>: the client requests data from us</li>
 * </ul>
 */
public class Operations
{
	/**
	 * Initializes an empty bare repository whose HEAD names the given branch, unborn until the first commit.
	 *
	 * @param store the storage backend
	 * @param path the root path of the bare Git repository
	 * @param branch the default branch, the one HEAD names
	 * @throws IllegalStateException if the repository is already initialized
	 * @throws IllegalArgumentException if the branch name does not follow the ref name rule
	 */
	public static void init(Storage.Type store, String path, String branch)
	{
		Git.refName(branch);
		path = Storage.normalize(path);
		synchronized( store )
		{
			if( store.containsEntry(path + "/HEAD") )
				throw new IllegalStateException("Repository already initialized");

			store.put(path + "/HEAD", "ref: refs/heads/" + branch + "\n");
			store.put(path + "/config", "[core]\n"
				+ "\trepositoryformatversion = 0\n"
				+ "\tfilemode = true\n"
				+ "\tbare = true\n");
			store.put(path + "/refs/heads/" + branch, "0000000000000000000000000000000000000000");
		}
	}

	/**
	 * Returns the branches, tags and HEAD refs.
	 *
	 * @param store the storage backend
	 * @param path the root path of the bare Git repository
	 * @return branches, tags and HEAD refs
	 */
	public static Map<String, String> refs(Storage.Type store, String path)
	{
		path = Storage.normalize(path);
		synchronized(store)
		{
			Map<String, String> refs = new HashMap<>();
			path = Storage.normalize(path);

			// Unborn refs (zero sha) are not advertised, an empty repository has no refs
			for( String file : store.list(path + "/refs/") )
			{
				String sha = store.getString(file).trim();
				if( !"0000000000000000000000000000000000000000".equals(sha) )
					refs.put(Storage.relativize(path, file), sha);
			}

			String headSha = refs.get("refs/heads/" + Git.headBranch(store.getString(path + "/HEAD")));
			if( headSha != null )
				refs.put("HEAD", headSha);

			return refs;
		}
	}

	/**
	 * Returns the peeled id of each ref that holds an annotated tag: the id of the object the tag finally points to,
	 * following a tag of a tag.
	 *
	 * @param store the storage backend
	 * @param path the root path of the bare Git repository
	 * @param refs the refs, as returned by {@link #refs(Storage.Type, String)}
	 * @return the peeled ids (ref name -> SHA hex), only for the refs to an annotated tag
	 */
	public static Map<String, String> peeled(Storage.Type store, String path, Map<String, String> refs)
	{
		path = Storage.normalize(path);
		Map<String, String> peeled = new HashMap<>();
		synchronized(store)
		{
			for( Map.Entry<String, String> ref : refs.entrySet() )
			{
				String sha = ref.getValue();
				Tuple<String, byte[]> object = Bare.object(store, path, sha);
				if( object == null || !"tag".equals(object.a) ) continue;
				Set<String> seen = new HashSet<>();
				while( object != null && "tag".equals(object.a) && seen.add(sha) )
				{
					sha = tagTarget(object.b);
					object = sha == null ? null : Bare.object(store, path, sha);
				}
				if( sha != null ) peeled.put(ref.getKey(), sha);
			}
		}
		return peeled;
	}

	/**
	 * Pushes refs and objects to the bare Git repository. A push never deletes the branch HEAD names, as git refuses
	 * it by default.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param refs the refs to update (ref name -> Tuple(oldSha, newSha))
	 * @param objects the list of Git objects (type, unwrapped content)
	 */
	public static void push(Storage.Type store, String root, Map<String, Tuple<String, String>> refs, List<Tuple<String, byte[]>> objects)
	{
		root = Storage.normalize(root);
		synchronized (store)
		{
			Map<String, Tuple<String, byte[]>> received = new HashMap<>();
			for( Tuple<String, byte[]> obj : objects )
				received.put(hash(obj.a, obj.b), obj);

			// the refs deleted by this push take no place: deleting a and creating a/b in one push is accepted
			Set<String> deleted = new HashSet<>();
			for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
				if( "0000000000000000000000000000000000000000".equals(entry.getValue().b) ) deleted.add(entry.getKey());

			// Defensive pass: validate all ref updates before writing anything
			List<String> written = new ArrayList<>();
			for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
			{
				String ref = entry.getKey();
				String prefix = null;
				if( ref != null && ref.startsWith("refs/heads/") ) prefix = "refs/heads/";
				else if( ref != null && ref.startsWith("refs/tags/") ) prefix = "refs/tags/";
				if( prefix == null )
					throw new IllegalArgumentException("Invalid ref name: " + ref);
				String name = Git.refName(ref.substring(prefix.length()));

				String oldSha = entry.getValue().a;
				String newSha = entry.getValue().b;

				// Deletion case: an existing ref must still hold the old id. A missing ref is already deleted, unless the
				// client expected it to hold an object of the repository: then it changed since the client read it
				if( "0000000000000000000000000000000000000000".equals(newSha) )
				{
					// as git refuses it by default: the next clone would check out nothing
					if( ref.equals("refs/heads/" + Git.headBranch(store.getString(root + "/HEAD"))) )
						throw new IllegalStateException("Deletion of the current branch prohibited: " + ref);
					String path = root + "/" + ref;
					if( !store.containsEntry(path) )
					{
						if( oldSha != null && oldSha.matches("[a-f0-9]{40}") && (received.containsKey(oldSha) || store.containsEntry(Bare.sha2path(root, oldSha))) )
							throw new IllegalStateException("Version mismatch. Pull for updates first");
						continue;
					}
					if( !store.getString(path).trim().equals(oldSha) )
						throw new IllegalStateException("Version mismatch. Pull for updates first");
					continue;
				}

				// Validate new SHA format
				if( !newSha.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + newSha);

				// a ref cannot be both a file and a folder, neither in the store nor among the refs of this push
				Bare.refConflict(store, root, prefix, name, deleted);
				for( String other : written )
					if( other.startsWith(ref + "/") || ref.startsWith(other + "/") )
						throw new IllegalArgumentException("Ref " + ref + " conflicts with ref " + other);
				written.add(ref);

				String path = root + "/" + ref;
				String current = store.containsEntry(path) ? store.getString(path).trim() : "0000000000000000000000000000000000000000";
				if( !current.equals(oldSha) )
					throw new IllegalStateException("Version mismatch. Pull for updates first");

				// Creation of a new or unborn ref: there is no previous history to descend from
				if( "0000000000000000000000000000000000000000".equals(oldSha) ) continue;

				if( !Bare.isAncestor(store, root, oldSha, newSha, objects) )
					throw new IllegalStateException("Non-fast-forward update is not allowed for ref: " + ref + ". Previous sha: " + oldSha + " Next sha: " + newSha);
			}

			// Defensive pass: validate all object constraints before writing
			for( Tuple<String, byte[]> obj : objects )
			{
				switch(obj.a)
				{
					case "commit":
					{
						String text = new String(obj.b, StandardCharsets.UTF_8);
						if (!text.startsWith("tree ")) throw new IllegalArgumentException("Invalid commit: missing tree");
						if (!text.contains("\nauthor ")) throw new IllegalArgumentException("Invalid commit: missing author");
						if (!text.contains("\ncommitter ")) throw new IllegalArgumentException("Invalid commit: missing committer");
						if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid commit: missing message separator");
						break;
					}
					case "tree":
					{
						for( Bare.TreeEntry entry : Bare.decodeTree(obj.b) )
						{
							if( SpecialNames.isGitmodules(entry.name.getBytes(StandardCharsets.UTF_8)) )
								throw new IllegalArgumentException("Submodules are not supported: " + entry.name);
						}
						break;
					}
					case "tag":
					{
						String text = new String(obj.b, StandardCharsets.UTF_8);
						if (!text.startsWith("object ")) throw new IllegalArgumentException("Invalid tag: missing object line");
						if (!text.contains("\ntype ")) throw new IllegalArgumentException("Invalid tag: missing type line");
						if (!text.contains("\ntagger ")) throw new IllegalArgumentException("Invalid tag: missing tagger");
						if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid tag: missing message separator");
						break;
					}
					default: break;
				}
			}

			// Connectivity pass: the client assumes this repository holds the complete history of the refs it
			// advertised, which is no longer true past a shallow boundary. Stored trees are always complete,
			// so only the received objects need to be checked. Commit parents may be missing (shallow pusher).
			for( Tuple<String, byte[]> obj : received.values() )
			{
				List<String> references = new ArrayList<>();
				if( "commit".equals(obj.a) ) references.add(Bare.parseCommitHeaders(obj.b).a);
				else if( "tag".equals(obj.a) ) references.add(tagTarget(obj.b));
				else if( "tree".equals(obj.a) )
					for( Bare.TreeEntry entry : Bare.decodeTree(obj.b) )
						references.add(entry.sha);

				for( String sha : references )
					if( sha == null || (!received.containsKey(sha) && !store.containsEntry(Bare.sha2path(root, sha))) )
						throw new IllegalStateException("Missing object " + sha + ": this push depends on history that is no longer "
							+ "available on the server. Rebase your changes onto the current branch and push again.");
			}

			// Refuse to update a ref to an unknown object, before any ref is written so that the push stays atomic
			for( Tuple<String, String> update : refs.values() )
			{
				String newSha = update.b;
				if( "0000000000000000000000000000000000000000".equals(newSha) ) continue;
				if( !received.containsKey(newSha) && !store.containsEntry(Bare.sha2path(root, newSha)) )
					throw new IllegalArgumentException("Missing object: " + newSha);
			}

			// Write all objects
			Map<String, List<String>> commits = new HashMap<>();
			for( Tuple<String, byte[]> obj : objects )
			{
				String sha = Bare.object(store, root, obj.a, obj.b);
				if( "commit".equals(obj.a) ) commits.put(sha, Bare.parseCommitHeaders(obj.b).b);
			}

			// A commit whose parent is not stored comes from a shallow pusher: it becomes a shallow boundary
			Set<String> boundary = Bare.shallow(store, root);
			boolean shallow = false;
			for( Map.Entry<String, List<String>> commit : commits.entrySet() )
			{
				for( String parent : commit.getValue() )
				{
					if( !store.containsEntry(Bare.sha2path(root, parent)) )
					{
						shallow |= boundary.add(commit.getKey());
						break;
					}
				}
			}
			if( shallow ) Bare.shallow(store, root, boundary);

			// Apply ref updates: deletions first, so that their names are free for the refs created after
			for( String ref : deleted )
				Bare.deleteRef(store, root, ref);
			for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
				if( !deleted.contains(entry.getKey()) )
					Bare.writeRef(store, root, entry.getKey(), entry.getValue().b);
		}
	}

	/**
	 * Removes the history older than the given depth from every branch and tag. Retained commits keep their sha,
	 * so existing clones and other copies of the repository stay compatible. The retained commits at the cut
	 * become shallow boundaries. Objects that are not reachable from any ref are removed as well.
	 *
	 * <p>The shallow file is written before any object is removed, so an interrupted prune leaves a consistent
	 * repository and can simply be run again.</p>
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param depth the number of commits to keep from each ref (1 keeps only the commits the refs point to),
	 * or 0 to keep the complete history and only remove unreachable objects
	 * @return the number of objects removed
	 */
	public static int prune(Storage.Type store, String root, int depth)
	{
		if( depth < 0 ) throw new IllegalArgumentException("Invalid depth: " + depth);
		String base = Storage.normalize(root);

		synchronized( store )
		{
			Set<String> previous = Bare.shallow(store, base);
			Set<String> boundary = new HashSet<>();
			Set<String> keep = new HashSet<>();
			Map<String, Integer> distance = new HashMap<>();
			Deque<String> queue = new ArrayDeque<>();

			// every ref is a tip at distance 0, tags are peeled down to what they point to
			for( String file : store.list(base + "/refs/") )
			{
				String sha = store.getString(file).trim();
				while( sha != null && sha.matches("[a-f0-9]{40}") )
				{
					Tuple<String, byte[]> object = Bare.object(store, base, sha);
					if( object == null ) break;

					if( "tag".equals(object.a) ) { keep.add(sha); sha = tagTarget(object.b); continue; }
					if( "commit".equals(object.a) && distance.putIfAbsent(sha, 0) == null ) queue.add(sha);
					else if( "tree".equals(object.a) ) collectTree(store, base, sha, keep);
					else if( "blob".equals(object.a) ) keep.add(sha);
					break;
				}
			}

			// breadth first so that each commit is reached at its shortest distance from a tip
			while( !queue.isEmpty() )
			{
				String sha = queue.poll();
				int d = distance.get(sha);
				Tuple<String, List<String>> headers = Bare.parseCommitHeaders(Bare.object(store, base, sha).b);
				keep.add(sha);
				collectTree(store, base, headers.a, keep);

				if( headers.b.isEmpty() ) continue;
				// a missing parent can only come from a shallow push, the commit is then a boundary as well
				if( previous.contains(sha) || (depth > 0 && d >= depth - 1)
					|| headers.b.stream().anyMatch(parent -> !store.containsEntry(Bare.sha2path(base, parent))) )
				{
					boundary.add(sha);
					continue;
				}

				for( String parent : headers.b )
					if( distance.putIfAbsent(parent, d + 1) == null ) queue.add(parent);
			}

			Bare.shallow(store, base, boundary);

			int removed = 0;
			String objects = base + "/objects/";
			for( String file : new ArrayList<>(store.list(objects)) )
			{
				String sha = Storage.relativize(objects, file).replace("/", "");
				if( sha.matches("[a-f0-9]{40}") && !keep.contains(sha) )
				{
					store.remove(file);
					removed++;
				}
			}
			return removed;
		}
	}

	/**
	 * Resets a bare Git repository by wiping all content and reinitializing it.
	 * All history and files are permanently destroyed. Existing clones will need to re-clone.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param branch the default branch of the new repository, the one HEAD names
	 * @throws IllegalArgumentException if the branch name does not follow the ref name rule (nothing is removed)
	 */
	public static void reset(Storage.Type store, String root, String branch)
	{
		Git.refName(branch);
		root = Storage.normalize(root);
		synchronized( store )
		{
			store.remove(root);
			init(store, root, branch);
		}
	}

	/**
	 * Computes the objects to send for a fetch, without shallow boundaries or depth: see
	 * {@link #pull(Storage.Type, String, Set, Set, Set, int)} for the wants served.
	 * <p>
	 * Minimal set = reachable(wants) minus reachable(haves).
	 * firstCommon = first commit encountered on any wants-path that belongs to the have-commit closure.
	 * - Treat only commits (and peeled tag targets) as frontier markers.
	 * - Include tag objects requested, but do not cross into targets that are already in the frontier.
	 * - Include all tree/subtree/blob objects for any included commit->s tree, unless reachable from the tree of a have commit.
	 *   Objects the client only holds in older history (e.g. a reverted file) are sent again, which is harmless.
	 */
	public static Tuple<String, List<Tuple<String, byte[]>>> pull(Storage.Type store, String root, Set<String> wants, Set<String> haves)
	{
		Triple<String, List<Tuple<String, byte[]>>, Set<String>> result = pull(store, root, wants, haves, Collections.emptySet(), 0);
		return Tuple.of(result.a, result.b);
	}

	/**
	 * Computes the objects to send for a fetch, honoring the shallow boundaries of the repository and
	 * an optional depth requested by the client. The history walk stops at the boundaries, so the parents
	 * of a boundary commit are never sent.
	 * <p>
	 * A want is served when it is the id a ref holds, or a commit reachable from one, as git serves wants over
	 * http (the refs may move between the advertisement and the fetch). Any other object, a tree or blob that no
	 * ref holds or an object no ref leads to, is refused, so it is never readable through a fetch.</p>
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param wants the objects requested by the client
	 * @param haves the commits the client already holds
	 * @param shallows the shallow boundaries the client declares for its own history
	 * @param depth the number of commits requested from each want, or 0 for the complete history
	 * @return the sha of the matched "haves" (can be null), the objects to send, and the boundary commits
	 * among the sent commits that the client must record as shallow
	 * @throws IllegalArgumentException if a sha is invalid, if a want is not served, or if a client with its own
	 * shallow boundaries requests a depth (deepening a shallow clone is not supported)
	 */
	public static Triple<String, List<Tuple<String, byte[]>>, Set<String>> pull(Storage.Type store, String root, Set<String> wants, Set<String> haves, Set<String> shallows, int depth)
	{
		if( depth < 0 ) throw new IllegalArgumentException("Invalid depth: " + depth);
		for( String s : shallows )
			if( !s.matches("[a-f0-9]{40}") )
				throw new IllegalArgumentException("Invalid SHA: " + s);
		for( String s : wants )
			if( !s.matches("[a-f0-9]{40}") )
				throw new IllegalArgumentException("Invalid SHA: " + s);
		for( String s : haves )
			if( !s.matches("[a-f0-9]{40}") )
				throw new IllegalArgumentException("Invalid SHA: " + s);

		Set<String> ancestors = new HashSet<>();
		Map<String, Tuple<String, byte[]>> delta = new HashMap<>();
		String ack = null;
		synchronized (store)
		{
			// a ref id, or a commit reachable from one: an object no ref leads to stays private
			Set<String> tips = new HashSet<>(refs(store, root).values());
			Set<String> others = new HashSet<>(wants);
			others.removeAll(tips);
			if( !others.isEmpty() )
			{
				Set<String> reachable = reachableCommits(store, root, tips, others);
				for( String s : others )
					if( !reachable.contains(s) ) throw new IllegalArgumentException("not our ref " + s);
			}

			// copied: removeIf below must not change the caller's set
			haves = new HashSet<>(haves);

			Set<String> boundary = Bare.shallow(store, root);
			if( depth > 0 )
			{
				boundary.addAll(cut(store, root, wants, boundary, depth));
				// over stateless http the client repeats the boundaries of the previous round,
				// any other boundary of its own would have to be deepened
				if( !boundary.containsAll(shallows) )
					throw new IllegalArgumentException("Deepening a shallow clone is not supported");
			}

			// retain only haves that point to commits
			haves.removeIf((sha) -> {
				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				return object == null || !object.a.equals("commit");
			});

			// the trees and blobs the client already holds through its have commits
			Set<String> known = new HashSet<>();
			for( String sha : haves )
				collectTree(store, root, Bare.parseCommitHeaders(Bare.object(store, root, sha).b).a, known);

			// find ancestors of haves
			Deque<String> work = new ArrayDeque<>(haves);
			while( !work.isEmpty() )
			{
				String sha = work.pop();
				if( ancestors.contains(sha) ) continue;

				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				if( object == null || !"commit".equals(object.a) ) continue;

				for( String parent : Bare.parseCommitHeaders(object.b).b )
				{
					if( ancestors.add(parent) ) work.push(parent);
				}
			}

			// add everything from the want until the first found have (if any)
			work = new ArrayDeque<>(wants);
			while( !work.isEmpty() )
			{
				String sha = work.pop();
				if( delta.containsKey(sha) ) continue;
				if( haves.contains(sha) ) { ack = sha; continue; }
				if( ancestors.contains(sha) ) continue;
				if( known.contains(sha) ) continue;

				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				if( object == null ) throw new IllegalArgumentException("Unknown requested object");

				switch(object.a)
				{
					case "tag":
					{
						String data = new String(object.b, StandardCharsets.ISO_8859_1);
						for( String line : data.split("\n") )
						{
							if( line.startsWith("object ") && line.length() >= 47 )
							{
								work.push(line.substring(7, 47));
								break;
							}
						}
						break;
					}
					case "commit":
					{
						// in case of branch that is merged, we can skip haves
						// so we need to check if this commit is an ancestor of any have

						Tuple<String, List<String>> h = Bare.parseCommitHeaders(object.b);
						if( h.a != null ) work.push(h.a);
						// the history stops at the shallow boundary
						if( !boundary.contains(sha) )
							for( String p : h.b ) work.push(p);
						break;
					}
					case "tree":
					{
						for( int i = 0; i < object.b.length; )
						{
							while( i < object.b.length && object.b[i] != ' ') i++;
							if( i >= object.b.length ) break;
							i++;
							while( i < object.b.length && object.b[i] != 0) i++;
							if( i >= object.b.length ) break;
							i++;
							if( i + 20 > object.b.length) break;

							work.addLast(Bare.sha2hex(object.b, i));
							i += 20;
						}
						break;
					}
					case "blob":
					{
						break; // nothing to explore
					}
				}

				// add to the result
				delta.put(sha, object);
			}

			boundary.retainAll(delta.keySet());
			return Triple.of(ack, new ArrayList<>(delta.values()), boundary);
		}
	}

	/**
	 * Collects the commits reachable from the given ids: tags are peeled, then the history is walked through the
	 * parents that are stored (a shallow history ends at its boundary). The walk stops once every sought commit is
	 * found.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param tips the ids the walk starts from
	 * @param sought the commits looked for
	 * @return the reachable commits found by the walk
	 */
	private static Set<String> reachableCommits(Storage.Type store, String root, Set<String> tips, Set<String> sought)
	{
		Set<String> seen = new HashSet<>();
		Set<String> commits = new HashSet<>();
		Deque<String> work = new ArrayDeque<>(tips);
		while( !work.isEmpty() )
		{
			String sha = work.pop();
			if( !seen.add(sha) ) continue;
			Tuple<String, byte[]> object = Bare.object(store, root, sha);
			if( object == null ) continue;
			if( "tag".equals(object.a) )
			{
				String target = tagTarget(object.b);
				if( target != null ) work.push(target);
			}
			else if( "commit".equals(object.a) )
			{
				commits.add(sha);
				if( commits.containsAll(sought) ) break;
				work.addAll(Bare.parseCommitHeaders(object.b).b);
			}
		}
		return commits;
	}

	/**
	 * Computes the commits at which a history of the requested depth is cut. Each want counts as depth 1.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param wants the commits (or tags) requested by the client
	 * @param boundary the existing shallow boundaries, which have no parents to follow
	 * @param depth the number of commits to keep from each want
	 * @return the commits at the requested depth that have parents
	 */
	private static Set<String> cut(Storage.Type store, String root, Set<String> wants, Set<String> boundary, int depth)
	{
		Set<String> cut = new HashSet<>();
		Map<String, Integer> distance = new HashMap<>();
		Deque<String> queue = new ArrayDeque<>();

		for( String want : wants )
		{
			String sha = want;
			Tuple<String, byte[]> object = Bare.object(store, root, sha);
			while( object != null && "tag".equals(object.a) )
			{
				sha = tagTarget(object.b);
				object = sha == null ? null : Bare.object(store, root, sha);
			}
			if( object != null && "commit".equals(object.a) && distance.putIfAbsent(sha, 0) == null )
				queue.add(sha);
		}

		// breadth first so that each commit is reached at its shortest distance from a want
		while( !queue.isEmpty() )
		{
			String sha = queue.poll();
			int d = distance.get(sha);
			if( boundary.contains(sha) ) continue;

			List<String> parents = Bare.parseCommitHeaders(Bare.object(store, root, sha).b).b;
			if( parents.isEmpty() ) continue;
			if( d >= depth - 1 ) { cut.add(sha); continue; }

			for( String parent : parents )
				if( distance.putIfAbsent(parent, d + 1) == null && store.containsEntry(Bare.sha2path(root, parent)) )
					queue.add(parent);
		}

		return cut;
	}

	/**
	 * Computes the sha of a Git object without storing it.
	 *
	 * @param type the Git object type
	 * @param content the unwrapped object content
	 * @return the object sha
	 */
	private static String hash(String type, byte[] content)
	{
		try
		{
			MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
			sha1.update((type + " " + content.length + "\0").getBytes(StandardCharsets.UTF_8));
			return Bare.sha2hex(sha1.digest(content));
		}
		catch(NoSuchAlgorithmException e)
		{
			throw new RuntimeException("SHA-1 not available", e);
		}
	}

	/**
	 * Returns the sha of the object a tag points to.
	 *
	 * @param tag the unwrapped tag object content
	 * @return the target sha, or null if the tag is malformed
	 */
	private static String tagTarget(byte[] tag)
	{
		for( String line : new String(tag, StandardCharsets.ISO_8859_1).split("\\n") )
			if( line.startsWith("object ") && line.length() >= 47 )
				return line.substring(7, 47);
		return null;
	}

	/**
	 * Collects the sha of a tree and of every tree and blob below it. Blobs are never read, and a
	 * subtree already collected is not walked again since the same sha means the same content.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param tree the sha of the tree to walk, or null
	 * @param known receives the collected shas
	 */
	private static void collectTree(Storage.Type store, String root, String tree, Set<String> known)
	{
		Deque<String> work = new ArrayDeque<>();
		if( tree != null && known.add(tree) ) work.push(tree);

		while( !work.isEmpty() )
		{
			Tuple<String, byte[]> object = Bare.object(store, root, work.pop());
			if( object == null || !"tree".equals(object.a) ) continue;

			byte[] data = object.b;
			for( int i = 0; i < data.length; )
			{
				int mark = i;
				while( i < data.length && data[i] != ' ' ) i++;
				if( i >= data.length ) break;
				String mode = new String(data, mark, i - mark, StandardCharsets.US_ASCII);
				i++;
				while( i < data.length && data[i] != 0 ) i++;
				if( i >= data.length ) break;
				i++;
				if( i + 20 > data.length ) break;

				String sha = Bare.sha2hex(data, i);
				i += 20;

				if( known.add(sha) && mode.equals("40000") )
					work.push(sha);
			}
		}
	}

}
