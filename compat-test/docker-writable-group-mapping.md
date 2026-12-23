# Docker group deployment

[Sonatype documents group deployment](https://help.sonatype.com/en/pushing-images-to-a-group-repository.html)
for licensed Nexus editions. Its [Docker group editor](https://github.com/sonatype/nexus-public/blob/81002aaed3223186db3f44335d364ab07e8066f9/public/common/components/nexus-coreui-plugin/src/frontend/src/components/pages/admin/Repositories/RepositoryFormConfig.js#L302-L312)
defaults `group.writableMember` to null. The [repository settings](https://help.sonatype.com/en/configurable-repository-fields.html)
describe a designated write target and ordered reads. kkRepo additionally requires the target to
be first so a push takes precedence over a proxy hit. Group deletion of published content is
disabled under the [OCI content management rules](https://github.com/opencontainers/distribution-spec/blob/main/spec.md#content-management).

For an opt-in comparison, point the existing Docker compatibility base URLs at dedicated
hosted connectors. Set `DOCKER_NEXUS_GROUP_COMPAT_BASE_URL` and
`DOCKER_NEXUS_PLUS_GROUP_COMPAT_BASE_URL` to groups configured to write to those hosted
repositories. Use disposable repositories, authenticated push and pull access, and set
`COMPAT_DOCKER_ENABLED=true`, `COMPAT_DOCKER_WRITE_ENABLED=true`,
`COMPAT_DOCKER_PATH_BASED=false`, and `COMPAT_DOCKER_WRITABLE_GROUP=true`.
Run `DockerRegistryBlackBoxCompatibilityTest#writableGroupPushIsReadableFromGroupAndDesignatedHostedConnector`.
The test pushes a unique image and compares manifest bytes, response digest and layer bytes via
both connectors. Leave the group-write flag off for Community Edition.

`DatabaseServerSmokeTest` independently exercises kkRepo with two application nodes per database,
including chunk continuation, target changes, reuse after a group HEAD, cleanup of the source
blob, mount, write policy and deletion boundaries.
