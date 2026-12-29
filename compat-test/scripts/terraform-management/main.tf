terraform {
  required_providers {
    sonatyperepo = {
      source  = "sonatype-nexus-community/sonatyperepo"
      version = "1.24.0"
    }
  }
}

provider "sonatyperepo" {}

variable "prefix" {
  type = string
}
variable "online" {
  type    = bool
  default = true
}
variable "fresh_import" {
  type    = bool
  default = false
}
variable "password" {
  type      = string
  sensitive = true
}
data "sonatyperepo_repositories" "all" {}

resource "sonatyperepo_blob_store_file" "files" {
  name = "${var.prefix}-files"
  path = "${var.prefix}-files"
}

resource "sonatyperepo_repository_maven2_hosted" "releases" {
  name   = "${var.prefix}-releases"
  online = var.online
  storage = {
    blob_store_name                = sonatyperepo_blob_store_file.files.name
    strict_content_type_validation = true
    write_policy                   = "ALLOW_ONCE"
  }
  component = {
    proprietary_components = true
  }
  maven = {
    version_policy = "RELEASE"
    layout_policy  = "STRICT"
  }
}

resource "sonatyperepo_routing_rule" "deny" {
  name        = "${var.prefix}-rule"
  description = "Compatibility test"
  mode        = "BLOCK"
  matchers    = ["^/private/.*"]
}

resource "sonatyperepo_repository_raw_proxy" "remote" {
  name   = "${var.prefix}-remote"
  online = var.online
  storage = {
    blob_store_name                = sonatyperepo_blob_store_file.files.name
    strict_content_type_validation = true
  }
  routing_rule = sonatyperepo_routing_rule.deny.name
  proxy = {
    remote_url       = "https://example.org/"
    content_max_age  = 1440
    metadata_max_age = 1440
  }
  negative_cache = {
    enabled      = true
    time_to_live = 17
  }
  http_client = {
    blocked    = true
    auto_block = true
  }
  raw = { content_disposition = "ATTACHMENT" }
}

resource "sonatyperepo_repository_raw_group" "group" {
  name   = "${var.prefix}-group"
  online = var.online
  storage = {
    blob_store_name                = sonatyperepo_blob_store_file.files.name
    strict_content_type_validation = true
  }
  group = {
    member_names = [sonatyperepo_repository_raw_proxy.remote.name]
  }
  raw = { content_disposition = "ATTACHMENT" }
}

resource "sonatyperepo_privilege_repository_view" "read" {
  name        = "${var.prefix}-read"
  description = "Read the test repository"
  format      = "maven2"
  repository  = sonatyperepo_repository_maven2_hosted.releases.name
  actions     = ["BROWSE", "READ"]
}

resource "sonatyperepo_role" "reader" {
  id          = "${var.prefix}-reader"
  name        = "${var.prefix}-reader"
  description = "Compatibility test"
  privileges  = [sonatyperepo_privilege_repository_view.read.name]
}

resource "sonatyperepo_user" "local" {
  user_id       = "${var.prefix}-user"
  first_name    = "Test"
  last_name     = "Reader"
  email_address = "${var.prefix}@example.org"
  status        = "active"
  password      = var.fresh_import ? null : var.password
  roles         = [sonatyperepo_role.reader.id]
}

variable "cleanup_policy" {
  type    = string
  default = null
}

locals {
  proxy_storage = {
    blob_store_name                = sonatyperepo_blob_store_file.files.name
    strict_content_type_validation = true
  }
  connection     = { timeout = 60, use_trust_store = false }
  negative_cache = { enabled = true, time_to_live = 1440 }
  registry = {
    remote_url       = "https://registry-1.docker.io"
    content_max_age  = 1440
    metadata_max_age = 1440
  }
}

resource "sonatyperepo_repository_maven2_proxy" "maven" {
  name         = "${var.prefix}-maven"
  online       = var.online
  routing_rule = sonatyperepo_routing_rule.deny.name
  storage      = local.proxy_storage
  proxy = {
    remote_url       = "https://repo.maven.apache.org/maven2"
    content_max_age  = -1
    metadata_max_age = 1440
  }
  negative_cache      = local.negative_cache
  http_client         = { blocked = false, auto_block = true, connection = local.connection }
  maven               = { version_policy = "RELEASE", layout_policy = "STRICT", content_disposition = "INLINE" }
  cleanup             = var.cleanup_policy == null ? null : { policy_names = [var.cleanup_policy] }
  repository_firewall = var.fresh_import ? null : { enabled = false }
}

resource "sonatyperepo_repository_docker_proxy" "docker" {
  name           = "${var.prefix}-docker"
  online         = var.online
  storage        = local.proxy_storage
  proxy          = local.registry
  negative_cache = local.negative_cache
  http_client = {
    blocked    = true
    auto_block = true
    connection = local.connection
    authentication = {
      type     = "username"
      username = "fixture"
      password = var.fresh_import ? null : var.password
    }
  }
  docker       = { force_basic_auth = true, v1_enabled = false }
  docker_proxy = { index_type = "REGISTRY", index_url = "https://index.docker.io" }
}

resource "sonatyperepo_repository_oci_proxy" "oci" {
  name           = "${var.prefix}-oci"
  online         = var.online
  storage        = local.proxy_storage
  proxy          = local.registry
  negative_cache = local.negative_cache
  http_client    = { blocked = true, auto_block = true, connection = local.connection }
  oci            = { force_basic_auth = true, v1_enabled = false }
  oci_proxy      = { index_type = "REGISTRY", index_url = "https://index.docker.io" }
  cosign         = { enforcement = "NONE" }
}
