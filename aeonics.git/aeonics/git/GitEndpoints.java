package aeonics.git;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.template.Parameter;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;

/**
 * Registers the three Git Smart HTTP endpoints for multi-repo support.
 * <p>
 * URL pattern: {@code {root}/{repoName}/info/refs}, {@code {root}/{repoName}/git-upload-pack},
 * {@code {root}/{repoName}/git-receive-pack} where root is configured via
 * {@code Manager.of(Config.class).get(Git.class, "root")}.
 * <p>
 * Repo lookup: the repo name is extracted from the URL path and matched exactly against the name of the
 * registered {@link GitRepo} entities.
 * <p>
 * Access: a request authenticates with HTTP Basic, the user login and a token of that user as the password.
 * Credentials that do not identify an active user are answered 401 with a Basic challenge, so that the git client
 * asks for them again. A valid token is refused with 403 when it lacks the configured scope or when the user is not
 * granted the repository (see {@link GitRepo}). The repository is looked up after these checks, so that an unknown
 * repository answers like an existing one.
 */
public class GitEndpoints
{
	private GitEndpoints() {}

	/**
	 * Registers all three git endpoints. Called during the RUN phase.
	 */
	public static void register()
	{
		String root = Manager.of(Config.class).get(Git.class, "root").asString();
		if( root == null || root.isEmpty() ) root = "/git";

		registerRefs(root);
		registerUpload(root);
		registerReceive(root);
	}

	/**
	 * Authenticates a git request using Basic auth and checks its access to the repository.
	 * The scheme name is case-insensitive (RFC 7235) and the credentials are split on the first colon (RFC 7617):
	 * the user login, then a token of that user. The validity of the token is extended only when both match.
	 *
	 * @param request the HTTP request data
	 * @param repo the repository name, as written in the request url
	 * @param operation the operation on the repository, {@code read} or {@code write}
	 * @return the authenticated user, or null when the credentials are missing or do not identify a user
	 * @throws HttpException 403 if the token lacks the configured scope or the user is not granted the operation
	 */
	private static User.Type authenticate(Data request, String repo, String operation)
	{
		String header = request.get("headers").asString("authorization");
		if( !header.regionMatches(true, 0, "Basic ", 0, 6) ) return null;

		// the typed login is never logged: people type their token in the login field
		String credentials;
		try { credentials = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8); }
		catch(IllegalArgumentException e) { refused(repo, operation); return null; }
		int colon = credentials.indexOf(':');
		if( colon < 0 ) { refused(repo, operation); return null; }

		String token = credentials.substring(colon + 1);
		Token t = Manager.of(Security.class).authenticate(token, false);
		User.Type user = t == null ? null : t.user();
		// the login is the name of the user, in any letter case and trimmed
		if( user == null || !user.name().equalsIgnoreCase(credentials.substring(0, colon).strip()) ) { refused(repo, operation); return null; }
		Manager.of(Security.class).authenticate(token, true);

		String scope = Manager.of(Config.class).get(Git.class, "scope").asString();
		if( scope == null || scope.isEmpty() ) scope = "git";
		if( !t.inScope(scope) || !Manager.of(Security.class).granted(user, "git", Data.map().put("repo", repo).put("operation", operation)) )
		{
			Manager.of(Logger.class).audit(Security.class, "Git {} on {} refused for {}", operation, repo, user.name());
			throw new HttpException(403, t.inScope(scope) ? "Access denied" : "Invalid scope");
		}

		return user;
	}

	/**
	 * Logs a git request whose credentials do not identify a user
	 *
	 * @param repo the repository name, as written in the request url
	 * @param operation the operation on the repository
	 */
	private static void refused(String repo, String operation)
	{
		Manager.of(Logger.class).audit(Security.class, "Git {} on {} refused: invalid credentials", operation, repo);
	}

	/**
	 * The 401 answer with the Basic challenge, so that the git client asks for credentials.
	 *
	 * @return the http response
	 */
	private static Data challenge()
	{
		return Data.map()
			.put("isHttpResponse", true)
			.put("code", 401)
			.put("headers", Data.map().put("WWW-Authenticate", "Basic realm=\"restricted\""));
	}

	/**
	 * Tells whether the request asks for protocol v2: the {@code Git-Protocol} header is a colon separated list of
	 * {@code key=value} parameters, and only {@code version=2} selects v2. Any other version is served as v1.
	 *
	 * @param request the HTTP request data
	 * @return true for protocol v2
	 */
	private static boolean isV2(Data request)
	{
		for( String parameter : request.get("headers").asString("git-protocol").split(":") )
			if( parameter.equals("version=2") ) return true;
		return false;
	}

	/**
	 * Resolves a GitRepo entity from the registry by its exact name, as git addresses a repository.
	 *
	 * @param repoName the repository name
	 * @return the GitRepo.Type entity
	 * @throws HttpException if the repo is not found or has no storage configured
	 */
	private static GitRepo.Type resolveRepo(String repoName)
	{
		GitRepo.Type repo = Registry.of(GitRepo.class).get(r -> r != null && repoName.equals(r.name()));
		if( repo == null ) throw new HttpException(404, "Repository not found: " + repoName);
		if( repo.store() == null ) throw new HttpException(500, "Repository has no storage configured");
		return repo;
	}

	private static void registerRefs(String root)
	{
		new Endpoint.Rest() { }
			.template()
			.summary("Returns GIT refs")
			.description("This endpoint is part of the smart http git protocol and returns the refs requested by the client")
			.add(new Parameter("service")
				.summary("Service")
				.description("The requested service: 'git-upload-pack' or 'git-receive-pack'")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("repo")
				.summary("Repository")
				.description("The target repository")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Endpoint.Rest.Type>cast()
			.process((data, user, request) ->
			{
				String service = data.asString("service");
				if( !service.equals("git-upload-pack") && !service.equals("git-receive-pack") )
					throw new HttpException(400, "Invalid service request");

				String repoName = data.asString("repo");
				user = authenticate(request.content(), repoName, service.equals("git-upload-pack") ? "read" : "write");
				if( user == null ) return challenge();

				GitRepo.Type repo = resolveRepo(repoName);
				Storage.Type store = repo.store();
				String repoRoot = repo.root();

				synchronized(store)
				{
					byte[] pack;
					if( isV2(request.content()) && service.equals("git-upload-pack") )
					{
						pack = ProtocolV2.encodeCapabilityAdvertisement();
					}
					else
					{
						Map<String, String> refs;
						String headBranch;
						try
						{
							refs = Operations.refs(store, repoRoot);
							headBranch = Git.headBranch(store.getString(repoRoot + "/HEAD"));
						}
						catch(IllegalStateException e) { throw new HttpException(400, "Repository HEAD is not a valid symbolic ref"); }
						Map<String, String> peeled = service.equals("git-upload-pack") ? Operations.peeled(store, repoRoot, refs) : Collections.emptyMap();
						pack = ProtocolV1.encodeRefsResponse(service, refs, peeled, Bare.shallow(store, repoRoot), headBranch);
					}

					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(pack, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", service.equals("git-upload-pack") ? "application/x-git-upload-pack-advertisement" : "application/x-git-receive-pack-advertisement");
				}
			})
			.url(root + "/{repo}/info/refs")
			.method("GET");
	}

	private static void registerUpload(String root)
	{
		new Endpoint.Rest() { }
			.template()
			.summary("Returns GIT objects")
			.description("This endpoint is part of the smart http git protocol and returns the response to a fetch/pull command")
			.add(new Parameter("repo")
				.summary("Repository")
				.description("The target repository")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Endpoint.Rest.Type>cast()
			.process((data, user, request) ->
			{
				String repoName = data.asString("repo");
				user = authenticate(request.content(), repoName, "read");
				if( user == null ) return challenge();

				GitRepo.Type repo = resolveRepo(repoName);
				Storage.Type store = repo.store();
				String repoRoot = repo.root();

				byte[] pack = null;

				synchronized(store)
				{
					try
					{
						if( !request.content().get("headers").asString("content-type").equals("application/x-git-upload-pack-request") )
							throw new HttpException(400, "Invalid mime type");

						String upload = request.content().get("body").asString();

						if( isV2(request.content()) )
						{
							String command = ProtocolV2.parseCommand(upload);
							if( "ls-refs".equals(command) )
							{
								Tuple<Boolean, Tuple<Boolean, List<String>>> args = ProtocolV2.decodeLsRefsRequest(upload);
								boolean symrefs = args.a;
								boolean peelArg = args.b.a;
								List<String> prefixes = args.b.b;

								Map<String, String> refs;
								String headBranch;
								try
								{
									refs = Operations.refs(store, repoRoot);
									headBranch = Git.headBranch(store.getString(repoRoot + "/HEAD"));
								}
								catch(IllegalStateException e) { throw new HttpException(400, "Repository HEAD is not a valid symbolic ref"); }

								Map<String, String> peeled = peelArg ? Operations.peeled(store, repoRoot, refs) : Collections.emptyMap();
								pack = ProtocolV2.encodeLsRefsResponse(refs, peeled, symrefs, peelArg, prefixes, headBranch, ProtocolV2.decodeLsRefsUnborn(upload));
							}
							else if( "fetch".equals(command) )
							{
								Tuple<Tuple<Set<String>, Set<String>>, Tuple<Boolean, Set<String>>> fetchArgs = ProtocolV2.decodeFetchRequest(upload);

								Set<String> wants = fetchArgs.a.a;
								Set<String> haves = fetchArgs.a.b;
								boolean done = fetchArgs.b.a;
								boolean noProgress = fetchArgs.b.b.contains("no-progress");
								Tuple<Set<String>, Integer> shallow = ProtocolV2.decodeFetchShallow(fetchArgs.b.b);

								Triple<String, List<Tuple<String, byte[]>>, Set<String>> objects = Operations.pull(
									store,
									repoRoot,
									wants,
									haves,
									shallow.a,
									shallow.b);

								pack = ProtocolV2.encodeFetchResponse(Tuple.of(objects.a, objects.b), done, noProgress, objects.c);
							}
							else
							{
								throw new HttpException(400, "Unknown or unsupported v2 command: " + command);
							}
						}
						else
						{
							Tuple<Set<String>, Set<String>> list = ProtocolV1.decodeUploadRequest(upload);
							Triple<Set<String>, Integer, Boolean> shallow = ProtocolV1.decodeUploadShallow(upload);
							boolean haves = !list.b.isEmpty();

							Triple<String, List<Tuple<String, byte[]>>, Set<String>> objects = Operations.pull(
								store,
								repoRoot,
								list.a,
								list.b,
								shallow.a,
								shallow.b);

							// the shallow section is only expected when the client requested a depth
							pack = ProtocolV1.encodeUploadResponse(Tuple.of(objects.a, objects.b), shallow.b > 0 ? objects.c : null, shallow.c, haves);
						}
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).info(Git.class, e);
						try( ByteArrayOutputStream out = new ByteArrayOutputStream() )
						{
							ProtocolV1.writePktLine(out, "ERR " + (e instanceof HttpException ? ((HttpException)e).data : e.getMessage()));
							ProtocolV1.writeFlush(out);
							pack = out.toByteArray();
						}
						catch (IOException x){ /* this never happens */ }
					}

					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(pack, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", "application/x-git-upload-pack-result");
				}
			})
			.url(root + "/{repo}/git-upload-pack")
			.method("POST");
	}

	private static void registerReceive(String root)
	{
		new Endpoint.Rest() { }
			.template()
			.summary("Accepts GIT objects")
			.description("This endpoint is part of the smart http git protocol and accepts objects for a push command")
			.add(new Parameter("repo")
				.summary("Repository")
				.description("The target repository")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Endpoint.Rest.Type>cast()
			.process((data, user, request) ->
			{
				String repoName = data.asString("repo");
				user = authenticate(request.content(), repoName, "write");
				if( user == null ) return challenge();

				GitRepo.Type repo = resolveRepo(repoName);
				Storage.Type store = repo.store();
				String repoRoot = repo.root();

				byte[] response = null;

				synchronized(store)
				{
					try
					{
						if( !request.content().get("headers").asString("content-type").equals("application/x-git-receive-pack-request") )
							throw new HttpException(400, "Invalid mime type");

						byte[] receive = request.content().get("body").asString().getBytes(StandardCharsets.ISO_8859_1);

						Tuple<Map<String, Tuple<String, String>>, List<Tuple<String, byte[]>>> list = ProtocolV1.decodeReceiveRequest(receive, store, repoRoot);
						Map<String, Tuple<String, String>> refs = list.a;
						List<Tuple<String, byte[]>> objects = list.b;

						Operations.push(
							store,
							repoRoot,
							refs,
							objects);

						// Compute affected files for the default branch and call onPush hook
						String defaultBranch = repo.branch();
						Tuple<String, String> branchRef = refs.get("refs/heads/" + defaultBranch);
						Set<Triple<String, byte[], byte[]>> affectedFiles = new HashSet<>();

						if( branchRef != null )
						{
							affectedFiles = Bare.affectedFiles(
								store,
								repoRoot,
								branchRef.a,
								branchRef.b);
						}

						String status = repo.onPush(refs, affectedFiles);

						if( status == null || status.isEmpty() )
						{
							if( branchRef == null )
								status = "No changes detected on '" + defaultBranch + "' branch.\nNothing to deploy.";
							else
								status = "Complete.";
						}

						response = ProtocolV1.encodeReceiveResponse(refs, status);
						Manager.of(Logger.class).audit(Security.class, "Git push to {} by {} accepted", repoName, user.name());
					}
					catch(Exception e)
					{
						Manager.of(Logger.class).audit(Security.class, "Git push to {} by {} refused: {}", repoName, user.name(), e.getMessage());
						Manager.of(Logger.class).info(Git.class, e);
						response = ProtocolV1.encodeReceiveError((e instanceof HttpException ? ((HttpException)e).data.toString() : e.getMessage()));
					}

					return Data.map()
						.put("isHttpResponse", true)
						.put("code", 200)
						.put("body", new String(response, StandardCharsets.ISO_8859_1))
						.put("headers", Data.map().put("content-encoding", null))
						.put("mime", "application/x-git-receive-pack-result");
				}
			})
			.url(root + "/{repo}/git-receive-pack")
			.method("POST");
	}
}
