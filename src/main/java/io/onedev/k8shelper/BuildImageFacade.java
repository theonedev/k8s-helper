package io.onedev.k8shelper;

import static io.onedev.commons.utils.StringUtils.parseQuoteTokens;
import static io.onedev.k8shelper.KubernetesHelper.replacePlaceholders;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.util.List;

import org.jspecify.annotations.Nullable;

import io.onedev.commons.bootstrap.Bootstrap;
import io.onedev.commons.utils.ExplicitException;
import io.onedev.commons.utils.FileUtils;
import io.onedev.commons.utils.PathUtils;
import io.onedev.commons.utils.TarUtils;
import io.onedev.commons.utils.command.Commandline;
import io.onedev.commons.utils.command.LineConsumer;
import io.onedev.commons.utils.command.StreamPumper;

public class BuildImageFacade extends LeafFacade {

	private static final long serialVersionUID = 1L;

	private final String buildPath;
	
	private final String dockerfile;
	
	private final Output output;

	private final List<RegistryLoginFacade> registryLogins;

	private final String platforms;

	private final String moreOptions;

	public BuildImageFacade(@Nullable String buildPath, @Nullable String dockerFile,
							Output output, List<RegistryLoginFacade> registryLogins,
							@Nullable String platforms, @Nullable String moreOptions) {
		this.buildPath = buildPath;
		this.dockerfile = dockerFile;
		this.output = output;
		this.registryLogins = registryLogins;
		this.platforms = platforms;
		this.moreOptions = moreOptions;
	}

	@Nullable
	public String getBuildPath() {
		return buildPath;
	}

	@Nullable
	public String getDockerfile() {
		return dockerfile;
	}

	public Output getOutput() {
		return output;
	}

	public List<RegistryLoginFacade> getRegistryLogins() {
		return registryLogins;
	}

	@Nullable
	public String getPlatforms() {
		return platforms;
	}

	@Nullable
	public String getMoreOptions() {
		return moreOptions;
	}

	public interface Output extends Serializable {

		/**
		 * Implementation of this method should add arguments to provided docker command to do the job
		 */
		void execute(Commandline docker, File hostBuildDir, LineConsumer infoLogger, LineConsumer errorLogger);

	}

	public static class RegistryOutput implements Output {

		private static final long serialVersionUID = 1L;

		private final String tags;

		private final boolean insecureRegistry;

		public RegistryOutput(String tags, boolean insecureRegistry) {
			this.tags = tags;
			this.insecureRegistry = insecureRegistry;
		}

		public String getTags() {
			return tags;
		}

		public List<String> getPushOptions() {
			if (insecureRegistry)
				return List.of("--output", "type=image,push=true,registry.insecure=true");
			else
				return List.of("--push");
		}

		@Override
		public void execute(Commandline docker, File hostBuildDir, LineConsumer infoLogger, LineConsumer errorLogger) {
			docker.addArgs(getPushOptions());
			String[] parsedTags = parseQuoteTokens(replacePlaceholders(tags, hostBuildDir));
			for (String tag : parsedTags)
				docker.addArgs("-t", tag);
			docker.execute(infoLogger, errorLogger).checkReturnCode();
		}
	}

	public static class OCIOutput implements Output {

		private static final long serialVersionUID = 1L;

		private final String destPath;

		public OCIOutput(String destPath) {
			this.destPath = destPath;
		}

		public String getDestPath() {
			return destPath;
		}

		@Override
		public void execute(Commandline docker, File hostBuildDir, LineConsumer infoLogger, LineConsumer errorLogger) {
			// No need to perform unauthorized host file access check here as this step should only be executed by trust projects
			if (!PathUtils.isSubPath(destPath))
				throw new ExplicitException("OCI output path should be a relative path not containing '..'");

			var destDir = new File(new File(hostBuildDir, "work"), replacePlaceholders(destPath, hostBuildDir));

			FileUtils.createDir(destDir);
			docker.addArgs("-o", "type=oci,dest=-");
			docker.execute(is -> Bootstrap.executorService.submit(() -> {
				try (is) {
					TarUtils.untar(is, destDir, false);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			}), StreamPumper.pumpTo(errorLogger), null).checkReturnCode();
		}
	}

}
