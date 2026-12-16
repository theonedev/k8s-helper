package io.onedev.k8shelper;

import static io.onedev.k8shelper.KubernetesHelper.GIT_TRUST_ALL_DIRS;
import static io.onedev.k8shelper.KubernetesHelper.buildWorkerClient;
import static io.onedev.k8shelper.KubernetesHelper.buildSSLFactory;
import static io.onedev.k8shelper.KubernetesHelper.changeOwner;
import static io.onedev.k8shelper.KubernetesHelper.checkWorkerStatus;
import static io.onedev.k8shelper.KubernetesHelper.cloneRepository;
import static io.onedev.k8shelper.KubernetesHelper.initRepository;
import static io.onedev.k8shelper.KubernetesHelper.newCacheProvisioner;
import static io.onedev.k8shelper.KubernetesHelper.newErrorLogger;
import static io.onedev.k8shelper.KubernetesHelper.newInfoLogger;
import static io.onedev.k8shelper.KubernetesHelper.readInt;
import static io.onedev.k8shelper.KubernetesHelper.setupGitCerts;
import static java.nio.charset.StandardCharsets.UTF_8;
import static jakarta.ws.rs.core.MediaType.APPLICATION_OCTET_STREAM;
import static org.apache.commons.lang3.SerializationUtils.deserialize;
import static org.apache.commons.lang3.SerializationUtils.serialize;
import static org.glassfish.jersey.client.ClientProperties.REQUEST_ENTITY_PROCESSING;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.onedev.commons.utils.ExceptionUtils;
import io.onedev.commons.utils.ExplicitException;
import io.onedev.commons.utils.FileUtils;
import io.onedev.commons.utils.TarUtils;
import io.onedev.commons.utils.TaskLogger;
import io.onedev.commons.utils.command.Commandline;
import io.onedev.commons.utils.command.LineConsumer;
import nl.altindag.ssl.SSLFactory;

public class WorkspaceHelper {

	public static final String ENV_WORKSPACE_TOKEN = "ONEDEV_WORKSPACE_TOKEN";
	
	public static final String ENV_RUNAS = "ONEDEV_RUNAS";

	public static final String ENV_ACCESS_TOKEN = "ONEDEV_ACCESS_TOKEN";

	public static final String ENV_TRUST_CERTS_FILE = "ONEDEV_TRUST_CERTS_FILE";

	public static final String ENV_WORKDIR = "ONEDEV_WORKDIR";

	public static final String WORKSPACE_PATH = "/onedev-workspace";

	public static final String SHUTDOWN_FILE = ".shutdown";

	public static final String UPLOAD_DATA_FILE = ".upload-data";

	public static final String TEARDOWN_DONE_FILE = ".teardown-done";

	public static final String CONTAINER_READY_FILE = ".container-ready";

	public static final String CONTAINER_READY_MESSAGE = "===== OneDev Workspace Container Ready =====";

	public static final String INIT_INFO_FILE = ".init-info";

	public static final String GIT_CLONE_SUCCESSFUL_FILE = ".git-clone-successful";

	public static final String SETUP_SCRIPT_NAME = "setup";

	public static final String TEARDOWN_SCRIPT_NAME = "teardown";

	public static final String TASK_SCRIPT_NAME = "task";

	public static final String ENV_TERM = "TERM";

	private static final Logger logger = LoggerFactory.getLogger(WorkspaceHelper.class);

	private static File getWorkspaceDir() {
		return new File(WORKSPACE_PATH);
	}

	private static File getWorkDir() {
		return new File(getWorkspaceDir(), "work");
	}

	public static File getTrustCertsDir() {
		return new File(getWorkspaceDir(), "trust-certs");
	} 

	public static Map<String, String> buildEnvVars(
			Map<String, String> customEnvVars, String serverUrl, String accessToken, 
			@Nullable String trustCertsFilePath, String workDir) {
		var envVars = new HashMap<String, String>();
		if (customEnvVars != null)
			envVars.putAll(customEnvVars);
		envVars.put(ENV_TERM, "xterm-256color");
		envVars.put("LANG", "C.UTF-8");
		envVars.put(KubernetesHelper.ENV_SERVER_URL, serverUrl);
		envVars.put(ENV_ACCESS_TOKEN, accessToken);
		envVars.put(ENV_WORKDIR, workDir);
		if (trustCertsFilePath != null)
			envVars.put(ENV_TRUST_CERTS_FILE, trustCertsFilePath);
		return envVars;
	}

	public static String buildEntrypointArgs(ScriptConfig scriptConfig, boolean indicateSuccessfulViaFile) {
		var entrypointArgs = new StringBuilder(GIT_TRUST_ALL_DIRS)
				.append(" && cd ").append(WORKSPACE_PATH).append("/work");
		if (scriptConfig.getSetupCommands() != null) {
			entrypointArgs
					.append(" && echo Running setup commands... && ")
					.append(buildScriptCommand(WORKSPACE_PATH, SETUP_SCRIPT_NAME, scriptConfig))
					.append(getReadyMarker(indicateSuccessfulViaFile))
					.append(" || exit 1");
		} else {
			entrypointArgs.append(getReadyMarker(indicateSuccessfulViaFile));
		}

		/*
		 * Teardown commands are run from entrypoint instead of being executed from outside, so 
		 * that they can access the container while it is still running. They are triggered either 
		 * by the stop signal (docker provisioned workspace), or by the shutdown file (kubernetes 
		 * provisioned workspace, whose main container is only signalled when the pod is deleted, 
		 * that is, after the sidecar uploaded cache and user data). The teardown done file tells 
		 * the sidecar that it can start uploading
		 */
		entrypointArgs.append("; teardown() { trap - TERM INT; ");
		if (scriptConfig.getTeardownCommands() != null) {
			entrypointArgs
					.append("echo Running teardown commands...; ")
					.append(buildScriptCommand(WORKSPACE_PATH, TEARDOWN_SCRIPT_NAME, scriptConfig))
					.append("; ");
		}
		entrypointArgs
				.append("touch ").append(WORKSPACE_PATH).append("/").append(TEARDOWN_DONE_FILE)
				.append("; exit 0; }")
				.append("; trap teardown TERM INT")
				.append("; while [ ! -f ").append(WORKSPACE_PATH).append("/").append(SHUTDOWN_FILE)
				.append(" ]; do sleep 1; done")
				.append("; teardown");
		return entrypointArgs.toString();
	}

	private static String buildScriptCommand(String workspaceDirPath, String scriptName, ScriptConfig scriptConfig) {
		var command = new StringBuilder(scriptConfig.getScriptExecutable());
		for (var option : scriptConfig.getScriptOptions())
			command.append(" ").append(option);
		return command.append(" ").append(getScriptPath(workspaceDirPath, scriptName, scriptConfig)).toString();
	}

	private static String getReadyMarker(boolean indicateSuccessfulViaFile) {
		if (indicateSuccessfulViaFile) {
			return new StringBuilder()
					.append(" && touch ")
					.append(WORKSPACE_PATH).append("/").append(CONTAINER_READY_FILE)
					.append(" && chmod +r ")
					.append(WORKSPACE_PATH).append("/").append(CONTAINER_READY_FILE)
					.toString();
		} else {
			return new StringBuilder()
					.append(" && echo " + CONTAINER_READY_MESSAGE)
					.toString();
		}
	}

	private static File getInitInfoFile() {
		return new File(getWorkspaceDir(), INIT_INFO_FILE);
	}
 
	private static TaskLogger newInfoTaskLogger() {	
		return new TaskLogger() {

			@Override
			public void log(String message, String sessionId) {
				logger.info(message);
			}

		};

	}

	public static void init(String serverUrl, String workspaceToken, String runAs) {
		FileUtils.createDir(getWorkDir());
		FileUtils.deletePath(getShutdownFile());
		FileUtils.deletePath(getTeardownDoneFile());
		FileUtils.deletePath(new File(getWorkspaceDir(), UPLOAD_DATA_FILE));

		SSLFactory sslFactory = buildSSLFactory(getTrustCertsDir());

		KubernetesWorkspaceData workspaceData = downloadWorkspaceData(serverUrl, workspaceToken, sslFactory);

		var cloneInfo = workspaceData.getCloneInfo();
		var cloneUrl = cloneInfo.getCloneUrl();
		setupRepository(getWorkspaceDir(), new Commandline("git"), 
				workspaceData.getUserName(), workspaceData.getUserEmail(), cloneInfo, workspaceData.getCommitHash(), 
				workspaceData.getBranch(), workspaceData.isRetrieveLfs(), workspaceData.isRetrieveSubmodules(),
				getTrustCertsDir(),
				WORKSPACE_PATH, cloneUrl, newInfoLogger(), newErrorLogger());

		new ConfigFileProvisioner(workspaceData.getConfigFiles()).provision(getWorkspaceDir(), newInfoTaskLogger());

		var cacheProvisioners = new ArrayList<CacheProvisioner>();
		for (var config : workspaceData.getCacheConfigs()) {
			var cacheProvisioner = newCacheProvisioner(serverUrl, "~api/worker/workspace-cache", 
					workspaceToken, config, getTrustCertsDir());
			cacheProvisioner.download(getWorkspaceDir(), newInfoTaskLogger(), true);
			cacheProvisioners.add(cacheProvisioner);
		}

		var userDataProvisioner = newUserDataProvisioner(
				serverUrl, workspaceToken, workspaceData.getUserDatas());
		userDataProvisioner.download(getWorkspaceDir(), newInfoTaskLogger());

		writeScripts(getWorkspaceDir(), workspaceData.getScriptConfig());

		writeInitInfo(new InitInfo(cacheProvisioners, userDataProvisioner));

		if (!runAs.equals("0:0"))
			changeOwner(getWorkspaceDir(), runAs, true);

		logger.info("Workspace initialized");
	}

	private static File getShutdownFile() {
		return new File(getWorkspaceDir(), SHUTDOWN_FILE);
	}

	private static File getTeardownDoneFile() {
		return new File(getWorkspaceDir(), TEARDOWN_DONE_FILE);
	}

	private static void awaitFile(File file) {
		while (!file.exists()) {
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
	}

	public static void sidecar(String serverUrl, String workspaceToken) {
		/*
		 * The shutdown file makes main container run teardown commands from its entrypoint, and 
		 * the done file is touched after they finish. Waiting for the done file hence also waits 
		 * for the shutdown, and makes sure that changes made by teardown commands are not missed 
		 * by the upload below
		 */
		awaitFile(getTeardownDoneFile());
		if (!new File(getWorkspaceDir(), UPLOAD_DATA_FILE).exists())
			return;

		InitInfo initInfo = readInitInfo();
		if (initInfo != null) {
			initInfo.userDataProvisioner.upload(getWorkspaceDir(), newInfoTaskLogger());

			for (var cacheProvisioner : initInfo.cacheProvisioners) {
				cacheProvisioner.upload(getWorkspaceDir(), newInfoTaskLogger());
			}
		}
	}

	private static KubernetesWorkspaceData downloadWorkspaceData(String serverUrl, String workspaceToken,
														   SSLFactory sslFactory) {
		Client client = buildWorkerClient(sslFactory);
		try {
			WebTarget target = client.target(serverUrl)
					.path("~api/worker/workspace-data")
					.queryParam("token", workspaceToken);
			Invocation.Builder builder = target.request();

			logger.info("Retrieving workspace data from {}...", serverUrl);
			byte[] dataBytes;
			try (Response response = builder.get()) {
				checkWorkerStatus("GET", target, response, workspaceToken);
				dataBytes = response.readEntity(byte[].class);
			}
			return deserialize(dataBytes);
		} finally {
			client.close();
		}
	}

	public static void setupRepository(File workspaceDir, Commandline git, String userName,
			String userEmail, CloneInfo cloneInfo, String commitHash, @Nullable String branch, 
			boolean retrieveLfs, boolean retrieveSubmodules, File trustCertsDir,
			String runtimeWorkspaceDirPath, String fetchUrl,
			LineConsumer infoLogger, LineConsumer warningLogger) {
		var workDir = new File(workspaceDir, "work");
		if (Files.isSymbolicLink(workDir.toPath()))
			throw new ExplicitException("Workspace work dir does not allow to be symbol link: " + workDir);
		var successfulFile = new File(workspaceDir, GIT_CLONE_SUCCESSFUL_FILE);
		if (Files.isRegularFile(successfulFile.toPath(), LinkOption.NOFOLLOW_LINKS)
				&& Files.exists(new File(workDir, ".git").toPath(), LinkOption.NOFOLLOW_LINKS)) {
			infoLogger.consume("Repository was cloned successfully, skipping git setup");
			return;
		}
		FileUtils.deletePath(successfulFile);

		infoLogger.consume("Initializing workspace git repository...");
		FileUtils.createDir(workDir);
		git.workingDir(workDir);

		initRepository(git, infoLogger, warningLogger);

		git.args("-c", "safe.directory=*", "config", "user.name", userName);
		git.execute(infoLogger, warningLogger).checkReturnCode();
		git.args("-c", "safe.directory=*", "config", "pull.rebase", "false");
		git.execute(infoLogger, warningLogger).checkReturnCode();
		git.args("-c", "safe.directory=*", "config", "user.email", userEmail);
		git.execute(infoLogger, warningLogger).checkReturnCode();

		git.clearArgs();
		var trustCertsFile = new File(workspaceDir, "trust-certs.pem");
		setupGitCerts(git, trustCertsDir, trustCertsFile,
				runtimeWorkspaceDirPath + "/" + trustCertsFile.getName(),
				infoLogger, warningLogger);
		cloneInfo.setupGitAuth(git, workspaceDir, runtimeWorkspaceDirPath,
				infoLogger, warningLogger);

		infoLogger.consume("Cloning repository...");
		cloneRepository(git, fetchUrl, cloneInfo.getCloneUrl(), branch, commitHash,
				retrieveLfs, retrieveSubmodules, 0, infoLogger, warningLogger);
		try {
			// Never mark success until checkout, submodules, and branch setup have all finished.
			Files.createFile(successfulFile.toPath());
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static String getScriptPath(String workspaceDirPath, String scriptName, ScriptConfig scriptConfig) {
		return workspaceDirPath + "/" + scriptName + scriptConfig.getScriptExtension();
	}

	public static void writeScripts(File workspaceDir, ScriptConfig scriptConfig) {
		writeScript(workspaceDir, SETUP_SCRIPT_NAME, scriptConfig.getSetupCommands(), scriptConfig);
		writeScript(workspaceDir, TEARDOWN_SCRIPT_NAME, scriptConfig.getTeardownCommands(), scriptConfig);
		writeScript(workspaceDir, TASK_SCRIPT_NAME, scriptConfig.getTaskCommands(), scriptConfig);
	}

	private static void writeScript(File workspaceDir, String scriptName, @Nullable String commands, ScriptConfig scriptConfig) {
		if (commands == null)
			return;
		var scriptFile = new File(workspaceDir, scriptName + scriptConfig.getScriptExtension());
		if (FileUtils.hasSymbolLinks(workspaceDir, scriptFile))
			throw new ExplicitException("Workspace script must not contain symbolic links: " + scriptFile);
		try {
			FileUtils.writeStringToFile(scriptFile, commands, UTF_8);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	public static boolean downloadUserData(String serverUrl, String token,
				String key, String path, File pathFile, @Nullable SSLFactory sslFactory) {
		Client client = buildWorkerClient(sslFactory);
		try {
			WebTarget target = client.target(serverUrl)
					.path("~api/worker/workspace-user-data")
					.queryParam("token", token)
					.queryParam("key", key)
					.queryParam("path", path);
			Invocation.Builder builder = target.request();
			try (Response response = builder.get()) {
				checkWorkerStatus("GET", target, response, token);
				try (InputStream is = response.readEntity(InputStream.class)) {
					boolean dataAvailable = readInt(is) != 0;
					if (dataAvailable)
						TarUtils.untar(is, pathFile, false);
					return dataAvailable;
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			}
		} finally {
			client.close();
		}
	}

	public static void uploadUserData(String serverUrl, String token,
				String key, String path, File pathDir, List<String> excludes, @Nullable SSLFactory sslFactory) {
		Client client = buildWorkerClient(sslFactory);
		client.property(REQUEST_ENTITY_PROCESSING, "CHUNKED");
		try {
			WebTarget target = client.target(serverUrl)
					.path("~api/worker/workspace-user-data")
					.queryParam("token", token)
					.queryParam("key", key)
					.queryParam("path", path);
			Invocation.Builder builder = target.request();
			StreamingOutput output = os -> TarUtils.tar(pathDir, excludes, os, false);
			try (Response response = builder.post(Entity.entity(output, APPLICATION_OCTET_STREAM))) {
				checkWorkerStatus("POST", target, response, token);
			}
		} finally {
			client.close();
		}
	}

	public static void notifyUserDataUploaded(String serverUrl, String token, String key, @Nullable SSLFactory sslFactory) {
		Client client = buildWorkerClient(sslFactory);
		try {
			WebTarget target = client.target(serverUrl)
					.path("~api/worker/workspace-user-data")
					.queryParam("token", token)
					.queryParam("key", key);
			Invocation.Builder builder = target.request();
			try (Response response = builder.put(Entity.entity(new byte[0], APPLICATION_OCTET_STREAM))) {
				checkWorkerStatus("PUT", target, response, token);
			}
		} finally {
			client.close();
		}
	}

	private static UserDataProvisioner newUserDataProvisioner(
			String serverUrl, String workspaceToken, List<UserDataFacade> userDatas) {
		return new UserDataProvisioner(userDatas) {

			@Override
			protected void download(String key, String path, File pathFile) {
				var sslFactory = KubernetesHelper.buildSSLFactory(WorkspaceHelper.getTrustCertsDir());
				downloadUserData(serverUrl, workspaceToken, key, path, pathFile, sslFactory);
			}

			@Override
			protected void upload(String key, String path, File pathFile, List<String> excludes) {
				var sslFactory = KubernetesHelper.buildSSLFactory(WorkspaceHelper.getTrustCertsDir());
				uploadUserData(serverUrl, workspaceToken, key, path, pathFile, excludes, sslFactory);
			}

			@Override
			protected void notifyUploaded(String key) {
				var sslFactory = KubernetesHelper.buildSSLFactory(WorkspaceHelper.getTrustCertsDir());
				notifyUserDataUploaded(serverUrl, workspaceToken, key, sslFactory);
			}

		};
	}

	private static void writeInitInfo(InitInfo initInfo) {
		try {
			FileUtils.writeByteArrayToFile(getInitInfoFile(), serialize(initInfo));
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	@Nullable
	private static InitInfo readInitInfo() {
		File file = getInitInfoFile();
		if (!file.exists())
			return null;
		try {
			byte[] bytes = org.apache.commons.io.FileUtils.readFileToByteArray(file);
			return deserialize(bytes);
		} catch (IOException e) {
			throw ExceptionUtils.unchecked(e);
		}
	}

	private static class InitInfo implements Serializable {

		private static final long serialVersionUID = 1L;

		final List<CacheProvisioner> cacheProvisioners;

		final UserDataProvisioner userDataProvisioner;

		public InitInfo(List<CacheProvisioner> cacheProvisioners, UserDataProvisioner userDataProvisioner) {
			this.cacheProvisioners = cacheProvisioners;
			this.userDataProvisioner = userDataProvisioner;
		}

	}

}
