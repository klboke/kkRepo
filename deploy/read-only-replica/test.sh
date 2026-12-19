#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
if [ -z "${MVN:-}" ] && [ -x .local/mvn ]; then MVN=.local/mvn; fi
"${MVN:-mvn}" -B -ntp -pl server -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest='ReadOnlyFilterTest,ManagementAuditFilterTest,SecurityAuthenticationServiceTest,PubProtocolHandlerTest,PubProxyServiceTest,OhpmProxyServiceTest,PubHostedServiceTest,PubGroupServiceTest,DatabaseBackendConfigurationTest,FileBlobStorageTest,DockerAuthServiceTest,DockerConnectorRuntimeTest,CleanupUsageTrackingServiceTest,CleanupQuartzScheduleManagerTest,CacheAbstractionBoundaryTest,SecurityManagementFilterTest,ConanAuthServiceTest,ConanServiceTest,AlpineServiceTest,AptServiceTest,CondaServiceTest,GitLfsHostedServiceTest,HelmGroupServiceTest,HuggingFaceServiceTest,MavenGroupServiceTest,PypiProxyServiceTest,RServiceTest,RubygemsServiceTest,SwiftServiceTest,RepositoryRuntimeRegistryTest' test
