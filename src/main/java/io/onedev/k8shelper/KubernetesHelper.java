package io.onedev.k8shelper;

import static com.google.common.base.Preconditions.checkNotNull;
import static io.onedev.commons.utils.FileUtils.hasSymbolLinks;
import static java.nio.charset.StandardCharsets.UTF_8;
import static jakarta.ws.rs.client.Entity.entity;
import static jakarta.ws.rs.core.MediaType.APPLICATION_OCTET_STREAM;
import static jakarta.ws.rs.core.Response.Status.NO_CONTENT;
import static jakarta.ws.rs.core.Response.Status.OK;
import static jakarta.ws.rs.core.Response.Status.UNAUTHORIZED;
import static org.apache.commons.io.FileUtils.readFileToString;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.time.DurationFormatUtils;
import org.glassfish.jersey.client.ClientConfig;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.client.HttpUrlConnectorProvider;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.onedev.commons.utils.ExplicitException;
import io.onedev.commons.utils.FileUtils;
import io.onedev.commons.utils.StringUtils;
import io.onedev.commons.utils.TarUtils;
import io.onedev.commons.utils.TaskLogger;
import io.onedev.commons.utils.command.Commandline;
import io.onedev.commons.utils.command.LineConsumer;
import nl.altindag.ssl.SSLFactory;
import nl.altindag.ssl.util.CertificateUtils;

public class KubernetesHelper {

	private static final Logger logger = LoggerFactory.getLogger(KubernetesHelper.class);

	// A digits-only host can be shorthand for an IPv4 address.
	private static final Pattern SINGLE_LABEL_HOST = Pattern.compile(
			"(?=.*[a-z-])[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.?", Pattern.CASE_INSENSITIVE);
	
	public static final String LOG_END_MESSAGE = "===== End of OneDev K8s Helper Log =====";

	public static final String IMAGE_REPO = "1dev/k8s-helper";

	public static final String WORKER_USER_AGENT = "OneDev-Worker/1.0";

	private static final int MAX_ERROR_BYTES = 2048;

	public static final String ENV_SERVER_URL = "ONEDEV_SERVER_URL";

	public static final String AUTHORIZATION = "OneDevAuthorization";

	public static final String BEARER = "Bearer";

	public static final String BUILD_VERSION = "buildVersion";
	
	public static final String ATTRIBUTES = "attributes";
	
	public static final String PLACEHOLDER_PREFIX = "<&onedev#";
	
	public static final String PLACEHOLDER_SUFFIX = "#onedev&>";

	private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile(PLACEHOLDER_PREFIX + "(.*?)" + PLACEHOLDER_SUFFIX);

	private static final String ESCAPED_CR = "#![<CR>]!#";

	public static final String WORKDIR = "work";

	public static final String GIT_TRUST_ALL_DIRS = "(touch \"$HOME/.gitconfig\" "
				+ "&& (grep -q 'directory=\\*' \"$HOME/.gitconfig\" "
				+ "|| printf '[safe]\\n\\tdirectory=*\\n' >> \"$HOME/.gitconfig\"))";
	
	/**
	 * This method does two things:
	 * 1. Set up git config file to trust the certificates. This way git operations inside
	 * command build step or workspace can trust certificates without using extra options
	 * 2. Set up git command line to add arguments to trust certificates for git operations
	 * preparing git repository to be used by command build step or workspace
	 */
	public static void setupGitCerts(Commandline git, File trustCertsDir, File trustCertsFile,
			String runtimeTrustCertsFilePath, LineConsumer stdoutLogger,
			LineConsumer stderrLogger) {
		var presetArgs = new ArrayList<String>(git.args());
		if (trustCertsDir.exists()) {
			List<String> certLines = new ArrayList<>();
			for (var file : trustCertsDir.listFiles()) {
				if (file.isFile() && !file.isHidden()) {
					try {
						certLines.addAll(FileUtils.readLines(file, UTF_8));
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				}
			}

			if (!certLines.isEmpty()) {
				if (Files.isSymbolicLink(trustCertsFile.toPath()))
					throw new ExplicitException("Git trust certificates file must not be a symbolic link: " + trustCertsFile);
				try {
					FileUtils.writeLines(trustCertsFile, certLines, "\n");
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
				runtimeTrustCertsFilePath = runtimeTrustCertsFilePath.replace("\\", "/");
				var trustCertsFilePath = trustCertsFile.getAbsolutePath().replace("\\", "/");
				git.args("-c", "safe.directory=*", "config", "http.sslCAInfo", runtimeTrustCertsFilePath);
				git.execute(stdoutLogger, stderrLogger).checkReturnCode();
				git.args(presetArgs);
				git.addArgs("-c", "http.sslCAInfo=" + trustCertsFilePath);
			}
		}
	}

	public static void checkStatus(Response response) {
		int status = response.getStatus();
		if (status != OK.getStatusCode() && status != NO_CONTENT.getStatusCode()) {
			String errorMessage = response.readEntity(String.class);
			if (StringUtils.isNotBlank(errorMessage)) {
				throw new RuntimeException(String.format("Http request failed (status code: %d, error message: %s)",
						status, errorMessage));
			} else if (status >= 500) {
				throw new RuntimeException("Http request failed with status " + status
						+ ", check server log for details");
			} else {
				throw new RuntimeException("Http request failed with status " + status);
			}
		}
	}

	private static void installGitLfs(Commandline git, LineConsumer stdoutLogger, LineConsumer stderrLogger) {
		git.args("-c", "safe.directory=*", "lfs", "install", "--local", "--force");
		git.execute(stdoutLogger, stderrLogger).checkReturnCode();
	}

	/**
	 * Initialize fresh metadata without letting Git inspect an existing repository.
	 * Working files are retained; submodule work trees are cleaned after fetching.
	 */
	public static void initRepository(Commandline git, LineConsumer stdoutLogger, LineConsumer stderrLogger) {
		var workDir = git.workingDir();
		if (Files.isSymbolicLink(workDir.toPath()))
			throw new ExplicitException("Git working directory must not be a symbolic link: " + workDir);
		FileUtils.deletePath(new File(workDir, ".git"));
		// Do not use leftover repository configuration when the fetched commit has none.
		FileUtils.deletePath(new File(workDir, ".gitmodules"));
		FileUtils.deletePath(new File(workDir, ".lfsconfig"));
		git.args("-c", "safe.directory=*", "init", "--template=", "-b", "main", ".");
		git.execute(new LineConsumer() {

			@Override
			public void consume(String line) {
				if (!line.startsWith("Initialized empty Git repository"))
					stdoutLogger.consume(line);
			}

		}, stderrLogger).checkReturnCode();
	}

	private static void cleanSubmoduleWorkTrees(Commandline git, String commit,
			LineConsumer stderrLogger) {
		var output = new ByteArrayOutputStream();
		git.args("-c", "safe.directory=*", "ls-tree", "--full-tree", "-r", "-z", commit);
		git.execute(output, stderrLogger).checkReturnCode();
		var entries = output.toByteArray();
		var submodulePrefix = "160000 commit ".getBytes(UTF_8);
		var workPath = git.workingDir().toPath().toAbsolutePath().normalize();
		for (int start = 0; start < entries.length;) {
			int end = start;
			while (end < entries.length && entries[end] != 0)
				end++;
			if (end - start >= submodulePrefix.length
					&& Arrays.equals(entries, start, start + submodulePrefix.length,
							submodulePrefix, 0, submodulePrefix.length)) {
				int pathStart = start + submodulePrefix.length;
				while (pathStart < end && entries[pathStart] != '\t')
					pathStart++;
				pathStart++;
				String path;
				try {
					// Only paths we delete need decoding; leave ordinary filenames to Git.
					path = UTF_8.newDecoder().decode(ByteBuffer.wrap(entries, pathStart, end - pathStart)).toString();
				} catch (CharacterCodingException e) {
					throw new ExplicitException("Submodule paths must be valid UTF-8 for safe submodule cleanup");
				}
				var submodulePath = workPath.resolve(path).normalize();
				if (!submodulePath.startsWith(workPath) || submodulePath.equals(workPath))
					throw new ExplicitException("Invalid submodule path: " + path);
				// The final component may be a link: delete it, never its target.
				if (hasSymbolLinks(workPath.toFile(), submodulePath.getParent().toFile()))
					throw new ExplicitException("Submodule path must not traverse symbolic links: " + path);
				FileUtils.deletePath(submodulePath.toFile());
			}
			start = end + 1;
		}
	}

	public static void setupOriginUrl(Commandline git, String remoteUrl, LineConsumer stdoutLogger, LineConsumer stderrLogger) {
		var originExists = new AtomicBoolean(false);
		git.args("-c", "safe.directory=*", "remote", "add", "origin", remoteUrl);
		var result = git.execute(stdoutLogger, new LineConsumer() {

			@Override
			public void consume(String line) {
				if (line.contains("remote origin already exists"))
					originExists.set(true);
				else
					stderrLogger.consume(line);
			}

		});

		if (originExists.get()) {
			git.args("-c", "safe.directory=*", "remote", "set-url", "origin", remoteUrl);
			result = git.execute(stdoutLogger, new LineConsumer() {

				@Override
				public void consume(String line) {
					stderrLogger.consume(line);
				}

			});
		}
		result.checkReturnCode();
		git.clearArgs();
	}

	/**
	 * The git arguments will be initialized with remote access arguments before calling this method.
	 * Also .git/config inside the git working directory should also be set up for runtime (while job
	 * or workspace runs) remote access
	 */
	public static void cloneRepository(Commandline git, String cloneUrl, String remoteUrl,
			@Nullable String branch, String commitHash, boolean withLfs, boolean withSubmodules,
			int cloneDepth, LineConsumer stdoutLogger, LineConsumer stderrLogger) {
		var presetArgs = new ArrayList<>(git.args());

		git.addArgs("-c", "safe.directory=*", "fetch", cloneUrl, "--force", "--progress");
		if (cloneDepth != 0)
			git.addArgs("--depth=" + cloneDepth);
		git.addArgs(commitHash);
		git.execute(stdoutLogger, stderrLogger).checkReturnCode();

		setupOriginUrl(git, remoteUrl, stdoutLogger, stderrLogger);

		if (withLfs)
			installGitLfs(git, stdoutLogger, stderrLogger);

		var fetched = commitHash != null ? commitHash : "FETCH_HEAD";

		// Read gitlinks from the fetched tree, never from leftover submodule metadata.
		// Empty outer submodule paths also eliminate all pre-existing nested repositories.
		cleanSubmoduleWorkTrees(git, fetched, stderrLogger);

		git.args(presetArgs);
		git.addArgs("-c", "safe.directory=*", "-c", "submodule.recurse=false",
				"checkout", "--force", "--progress", "--quiet", fetched);
		git.execute(stdoutLogger, new LineConsumer() {

			@Override
			public void consume(String line) {
				if (line.startsWith("Filtering content:"))
					stdoutLogger.consume(line);
				else
					stderrLogger.consume(line);
			}

		}).checkReturnCode();

		if (withSubmodules && new File(git.workingDir(), ".gitmodules").exists()) {
			stdoutLogger.consume("Retrieving submodules...");

			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "submodule", "update", "--init", "--recursive", "--force", "--quiet");
			if (cloneDepth != 0)
				git.addArgs("--depth=" + cloneDepth);
			git.execute(stdoutLogger, new LineConsumer() {

				@Override
				public void consume(String line) {
					if (line.contains("Submodule") && line.contains("registered for path")
							|| line.startsWith("From ") || line.startsWith(" * branch")
							|| line.startsWith(" +") && line.contains("->")) {
						stdoutLogger.consume(line);
					} else {
						stderrLogger.consume(line);
					}
				}

			}).checkReturnCode();

			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "submodule", "foreach", "--quiet", "--recursive", """
					branch=$(git symbolic-ref --short refs/remotes/origin/HEAD 2>/dev/null); \
					if [ -n "$branch" ]; then \
						branch=${branch#origin/}; \
						git fetch origin "$branch:refs/remotes/origin/$branch" --quiet && \
						git checkout -B "$branch" "$sha1" --quiet && \
						git branch --set-upstream-to="origin/$branch" "$branch" >/dev/null || true; \
					fi
					""");
			git.execute(stdoutLogger, stderrLogger).checkReturnCode();

			git.args("-c", "safe.directory=*", "submodule", "foreach", "--quiet", "--recursive", """
					for key in http.sslCAInfo core.sshCommand user.name user.email pull.rebase; do \
						value=$(git -C "$toplevel" config --get "$key"); \
						if [ -n "$value" ]; then git config "$key" "$value"; fi; \
					done; \
					git -C "$toplevel" config --name-only --get-regexp '^http\\..*\\.extraheader$' | \
					while IFS= read -r key; do \
						value=$(git -C "$toplevel" config --get "$key"); \
						git config "$key" "$value"; \
					done
					""");
			git.execute(stdoutLogger, stderrLogger).checkReturnCode();
		}

		if (branch != null) {
			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "update-ref", branch2ref(branch), fetched);
			git.execute(stdoutLogger, stderrLogger).checkReturnCode();

			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "checkout", branch);
			git.execute(stdoutLogger, new LineConsumer() {

				@Override
				public void consume(String line) {
					if (line.contains("Switched to branch"))
						stdoutLogger.consume(line);
					else
						stderrLogger.consume(line);
				}

			}).checkReturnCode();

			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "update-ref", "refs/remotes/origin/" + branch, fetched);
			git.execute(stdoutLogger, stderrLogger).checkReturnCode();

			git.args(presetArgs);
			git.addArgs("-c", "safe.directory=*", "branch", "--set-upstream-to=origin/" + branch, branch);
			git.execute(stdoutLogger, stderrLogger).checkReturnCode();
		}
		git.args(presetArgs);
	}

	public static SSLFactory buildSSLFactory(File trustCertsDir) {
		SSLFactory.Builder builder = SSLFactory.builder().withDefaultTrustMaterial();
		if (trustCertsDir.exists()) {
			for (var file : trustCertsDir.listFiles()) {
				if (file.isFile() && !file.isHidden()) {
					String certContent = null;
					try {
						certContent = readFileToString(file, UTF_8);
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
					var certificates = CertificateUtils.parsePemCertificate(certContent);
					if (!certificates.isEmpty()) {
						builder.withTrustMaterial(certificates);
					} else {
						throw new ExplicitException("Base64 encoded PEM certificate beginning with -----BEGIN CERTIFICATE----- and ending with -----END CERTIFICATE----- is expected: " + file.getAbsolutePath());
					}
				}
			}
		}
		return builder.build();
	}

	/**
	 * Returns the explicit SNI name needed for a single-label hostname. JSSE supplies SNI for dotted DNS names.
	 */
	@Nullable
	public static SNIHostName getSingleLabelServerName(@Nullable String host) {
		if (host == null || !SINGLE_LABEL_HOST.matcher(host).matches())
			return null;
		if (host.endsWith("."))
			host = host.substring(0, host.length() - 1);
		return new SNIHostName(host);
	}

	/**
	 * Builds a client for worker API requests and agent library downloads. These requests
	 * may pass through a reverse proxy, so they use a consistent OneDev User-Agent.
	 */
	public static Client buildWorkerClient(@Nullable SSLFactory sslFactory) {
		var socketFactory = new SniSocketFactory(sslFactory != null
				? sslFactory.getSslSocketFactory()
				: HttpsURLConnection.getDefaultSSLSocketFactory());
		var connector = new HttpUrlConnectorProvider().connectionFactory(new HttpUrlConnectorProvider.ConnectionFactory() {
			@Override
			public HttpURLConnection getConnection(URL url) throws IOException {
				return getConnection(url, null);
			}

			@Override
			public HttpURLConnection getConnection(URL url, Proxy proxy) throws IOException {
				var connection = (HttpURLConnection) (proxy != null ? url.openConnection(proxy) : url.openConnection());
				if (connection instanceof HttpsURLConnection https)
					https.setSSLSocketFactory(socketFactory);
				return connection;
			}
		});
		var builder = ClientBuilder.newBuilder().withConfig(new ClientConfig().connectorProvider(connector));
		if (sslFactory != null)
			builder.sslContext(sslFactory.getSslContext()).hostnameVerifier(sslFactory.getHostnameVerifier());
		return builder.build().register((ClientRequestFilter) request ->
				request.getHeaders().putSingle(HttpHeaders.USER_AGENT, WORKER_USER_AGENT));
	}

	/**
	 * Accepts HTTP 200 and 204. On failure, reports the request path without its query
	 * string and includes proxy diagnostics. Use {@link #checkStatus(Response)} for
	 * internal cluster requests.
	 *
	 * @param secrets tokens and other credentials to redact if echoed in the response
	 */
	public static void checkWorkerStatus(String method, WebTarget target, Response response, String... secrets) {
		int status = response.getStatus();
		if (status == OK.getStatusCode() || status == NO_CONTENT.getStatusCode())
			return;

		String detail = null;
		// Proxies can return HTML pages that echo the full request URL and credentials.
		if (MediaType.TEXT_PLAIN_TYPE.isCompatible(response.getMediaType()) && response.hasEntity()) {
			try (var stream = response.readEntity(InputStream.class)) {
				var bytes = stream.readNBytes(MAX_ERROR_BYTES + 1);
				if (bytes.length <= MAX_ERROR_BYTES)
					detail = new String(bytes, UTF_8).strip();
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}
		throw workerRequestFailed(method, target.getUri().getRawPath(), status,
				response.getHeaderString("Server"), response.getHeaderString("CF-Ray"), detail, secrets);
	}

	public static ExplicitException workerRequestFailed(String method, String path, int status,
			@Nullable String server, @Nullable String ray, @Nullable String detail, String... secrets) {
		var message = method + " " + path + " failed (HTTP " + status + ")";
		if (StringUtils.isNotBlank(server))
			message += "\nServer: " + server;
		if (StringUtils.isNotBlank(ray))
			message += "\nCF-Ray: " + ray;
		if (StringUtils.isNotBlank(detail))
			message += "\n" + detail;
		if (status == 403)
			message += "\nCheck reverse proxy and web application firewall rules for this path.";
		for (var secret : secrets) {
			if (StringUtils.isNotEmpty(secret))
				message = message.replace(secret, "******");
		}
		return new ExplicitException(message);
	}

	public static CacheAvailability downloadCache(String serverUrl, String apiPath, 
			String token, String key, @Nullable String checksum, String path,
			File cacheDir, @Nullable SSLFactory sslFactory) {
		return downloadCache(serverUrl, apiPath, token, key, checksum, path, cacheDir, sslFactory, false);
	}

	public static CacheAvailability downloadCache(String serverUrl, String apiPath,
			String token, String key, @Nullable String checksum, String path,
			File cacheDir, @Nullable SSLFactory sslFactory, boolean allowExternalSymlinks) {
		Client client = buildWorkerClient(sslFactory);
		try {
			WebTarget target = client.target(serverUrl)
					.path(apiPath)
					.queryParam("token", token)
					.queryParam("key", key)
					.queryParam("checksum", checksum)
					.queryParam("path", path);
			Invocation.Builder builder = target.request();
			try (Response response = builder.get()) {
				checkWorkerStatus("GET", target, response, token);
				try (InputStream is = response.readEntity(InputStream.class)) {
					CacheAvailability availability = CacheAvailability.values()[is.read()];
					if (availability != CacheAvailability.NOT_FOUND)
						TarUtils.untar(is, cacheDir, false, allowExternalSymlinks);
					return availability;
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			}
		} finally {
			client.close();
		}
	}

	public static boolean uploadCache(String serverUrl, String apiPath, String token,
			CacheConfigFacade cacheConfig, String path, File cacheDir, List<String> excludes,
			@Nullable SSLFactory sslFactory) {
		var key = cacheConfig.getKey();
		var checksum = cacheConfig.getChecksum();
		var projectPath = cacheConfig.getUploadProjectPath();
		Client client = buildWorkerClient(sslFactory);
		client.property(ClientProperties.REQUEST_ENTITY_PROCESSING, "CHUNKED");
		try {
			WebTarget target = client.target(serverUrl)
					.path(apiPath)
					.queryParam("token", token)
					.queryParam("projectPath", projectPath);
			Invocation.Builder builder = target.request();
			var accessToken = cacheConfig.getUploadAccessToken();
			if (accessToken != null)
				builder.header(AUTHORIZATION, BEARER + " " + accessToken);
			try (Response response = builder.head()) {
				if (response.getStatus() == UNAUTHORIZED.getStatusCode())
					return false;
				checkWorkerStatus("HEAD", target, response, token, accessToken);
			}

			builder = target
					.queryParam("key", key)
					.queryParam("checksum", checksum)
					.queryParam("path", path)
					.request();
			if (accessToken != null)
				builder.header(AUTHORIZATION, BEARER + " " + accessToken);
			StreamingOutput output = os -> TarUtils.tar(cacheDir, excludes, os, false);
			try (Response response = builder.post(entity(output, APPLICATION_OCTET_STREAM))) {
				checkWorkerStatus("POST", target, response, token, accessToken);
				return true;
			}
		} finally {
			client.close();
		}
	}

	public static void uploadCacheThenLog(String serverUrl, String apiPath, String token, CacheConfigFacade cacheConfig,
				String path, File cacheDir, List<String> excludes, @Nullable SSLFactory sslFactory) {
		if (uploadCache(serverUrl, apiPath, token, cacheConfig, path, cacheDir, excludes, sslFactory))
			logger.info("Uploaded " + cacheConfig.describeUpload(path));
		else
			logger.warn("Not authorized to upload " + cacheConfig.describeUpload(path));
	}

	public static String requireServerUrl() {
		return checkNotNull(System.getenv(ENV_SERVER_URL));
	}

	public static void logFailure(Logger logger, Throwable e) {
		logger.error(TaskLogger.wrapWithAnsiError(TaskLogger.toString(null, e)));
	}

	public static void changeOwner(File dirOrFile, String owner) {
		changeOwner(dirOrFile, owner, false);
	}

	public static void changeOwner(File dirOrFile, String owner, boolean excludeTrustCerts) {
		if (!excludeTrustCerts) {
			executeChown(owner, dirOrFile, true);
			return;
		}
		executeChown(owner, dirOrFile, false);
		if (!dirOrFile.isDirectory()) 
			return;
		File[] children = dirOrFile.listFiles();
		if (children != null) {
			for (File child : children) {
				if (!excludeTrustCerts || !child.getName().equals("trust-certs"))
					executeChown(owner, child, true);
			}
		}
	}

	private static void executeChown(String owner, File dirOrFile, boolean recursive) {
		var chown = new Commandline("chown");
		if (recursive)
			chown.addArgs("-R");
		chown.addArgs(owner, dirOrFile.getAbsolutePath());
		chown.execute(new LineConsumer() {
			@Override
			public void consume(String line) {
				logger.info(line);
			}
		}, new LineConsumer() {
			@Override
			public void consume(String line) {
				logger.error(line);
			}

		}).checkReturnCode();
	}

	public static String formatDuration(long durationMillis) {
		if (durationMillis < 0)
			durationMillis = 0;
		return DurationFormatUtils.formatDurationWords(durationMillis, true, true);
	}

	public static Collection<String> parsePlaceholders(String string) {
		Collection<String> placeholderFiles = new HashSet<>();
		Matcher matcher = PLACEHOLDER_PATTERN.matcher(string);  
        while (matcher.find())   
        	placeholderFiles.add(matcher.group(1));
		return placeholderFiles;
	}

	public static Map<String, String> readPlaceholderValues(File baseDir, Collection<String> placeholders) {
		Map<String, String> placeholderValues = new HashMap<>();
		for (String placeholder: placeholders) {
			if (placeholder.contains(".."))
				throw new ExplicitException("Placeholder does not allow to contain '..': " + placeholder);
			File file = new File(baseDir, placeholder);
			if (hasSymbolLinks(baseDir, file))
				throw new ExplicitException("Placeholder does not allow to contain symbol links: " + placeholder);
			if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
				try {
					placeholderValues.put(placeholder, readFileToString(file, UTF_8).trim());
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			}
		}
		return placeholderValues;
	}

	public static String replacePlaceholders(String string, Map<String, String> placeholderValues) {
		Matcher matcher = PLACEHOLDER_PATTERN.matcher(string);  
        StringBuffer buffer = new StringBuffer();  
        while (matcher.find()) {  
        	String placeholder = matcher.group(1);
        	String placeholderValue = placeholderValues.get(placeholder);
        	if (placeholderValue != null) {
        		matcher.appendReplacement(buffer, Matcher.quoteReplacement(placeholderValue));
        	} else if (placeholder.startsWith(WORKDIR + "/")) {
        		throw new ExplicitException("Error replacing placeholder: unable to find file '" 
        				+ placeholder.substring(WORKDIR.length() + 1) + "' in workdir");
        	} else if (placeholder.startsWith(ATTRIBUTES + "/")) {
        		throw new ExplicitException("Error replacing placeholder: agent attribute '" 
        				+ placeholder.substring(ATTRIBUTES.length() + 1) + "' does not exist");
        	} else if (placeholder.equals(BUILD_VERSION)){ 
        		throw new ExplicitException("Error replacing placeholder: build version not set yet");
        	}
         }  
         matcher.appendTail(buffer);  
         return buffer.toString();
	}
	
	public static String replacePlaceholders(String string, File baseDir) {
		Collection<String> placeholders = parsePlaceholders(string);
		Map<String, String> placeholderValues = readPlaceholderValues(baseDir, placeholders);
		return replacePlaceholders(string, placeholderValues);
	}
	
	public static Collection<String> replacePlaceholders(Collection<String> collection, 
			Map<String, String> placeholderValues) {
		Collection<String> replacedCollection = new ArrayList<>();
		for (String each: collection) 
			replacedCollection.add(replacePlaceholders(each, placeholderValues));
		return replacedCollection;
	}
	
	public static Collection<String> replacePlaceholders(Collection<String> collection, File baseDir) {
		Collection<String> replacedCollection = new ArrayList<>();
		for (String each: collection)
			replacedCollection.add(replacePlaceholders(each, baseDir));
		return replacedCollection;
	}

	public static String getVersion() {
		try (InputStream is = KubernetesHelper.class.getClassLoader().getResourceAsStream("k8s-helper-version.properties")) {
			ByteArrayOutputStream baos = new ByteArrayOutputStream();
			IOUtils.copy(is, baos);
			return baos.toString();
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static CacheProvisioner newCacheProvisioner(String serverUrl, String apiPath,
				String token, CacheConfigFacade config, File trustCertsDir) {
		return newCacheProvisioner(serverUrl, apiPath, token, config, trustCertsDir, false);
	}

	/** External targets are only safe when restored and used inside an isolated job container. */
	public static CacheProvisioner newCacheProvisioner(String serverUrl, String apiPath,
				String token, CacheConfigFacade config, File trustCertsDir,
				boolean allowExternalSymlinks) {
		return new CacheProvisioner(config, allowExternalSymlinks) {

			@Override
			protected CacheAvailability download(String key, @Nullable String checksum,
					String path, File pathDir) {
				var sslFactory = KubernetesHelper.buildSSLFactory(trustCertsDir);
				return KubernetesHelper.downloadCache(serverUrl, apiPath, token,
						key, checksum, path, pathDir, sslFactory, isAllowExternalSymlinks());
			}

			@Override
			protected boolean upload(CacheConfigFacade config, String path, File pathDir, List<String> excludes) {
				var sslFactory = KubernetesHelper.buildSSLFactory(trustCertsDir);
				return KubernetesHelper.uploadCache(serverUrl, apiPath, token, config,
						path, pathDir, excludes, sslFactory);
			}
			
		};
	}

	public static int readInt(InputStream is) {
		try {
			byte[] intBytes = new byte[4];
			if (IOUtils.read(is, intBytes) != intBytes.length)
				throw new ExplicitException("Invalid input stream");
			return ByteBuffer.wrap(intBytes).getInt();
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static void writeInt(OutputStream os, int value) {
		try {
			os.write(ByteBuffer.allocate(4).putInt(value).array());
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static void writeString(OutputStream os, String value) {
		try {
			byte[] valueBytes = value.getBytes(UTF_8);
			os.write(ByteBuffer.allocate(4).putInt(valueBytes.length).array());
			os.write(valueBytes);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}
	
	public static String readString(InputStream is) {
		try {
			byte[] lengthBytes = new byte[4];
			if (IOUtils.read(is, lengthBytes) != lengthBytes.length)
				throw new ExplicitException("Invalid input stream");
			int length = ByteBuffer.wrap(lengthBytes).getInt();
			byte[] stringBytes = new byte[length];
			if (IOUtils.read(is, stringBytes) != stringBytes.length)
				throw new ExplicitException("Invalid input stream");
			return new String(stringBytes, UTF_8);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static String escapeStartCR(String line, Function<String, String> messageTransformer) {
		if (line.startsWith("\r"))
			line = ESCAPED_CR + messageTransformer.apply(line.substring(1));
		return line;
	}

	public static String unescapeStartCR(String line) {
		if (line.startsWith(ESCAPED_CR))
			line = "\r" + line.substring(ESCAPED_CR.length());
		return line;
	}
	
	@Nullable
	public static String ref2branch(String refName) {
		if (refName.startsWith("refs/heads/"))
			return refName.substring("refs/heads/".length());
		else
			return null;
	}

	public static String branch2ref(String branch) {
		if (!branch.startsWith("refs/heads/"))
			return "refs/heads/" + branch;
		else 
			return branch;
	}

	static LineConsumer newInfoLogger() {
		return new LineConsumer() {

			@Override
			public void consume(String line) {
				System.out.println(escapeStartCR(line, Function.identity()));
			}

		};
	}

	static LineConsumer newErrorLogger() {
		return new LineConsumer() {

			@Override
			public void consume(String line) {
				System.out.println(escapeStartCR(line, TaskLogger::wrapWithAnsiWarning));
			}

		};
	}
	
}
