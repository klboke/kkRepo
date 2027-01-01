const createUrls = require("../../admin-ui/src/main/resources/META-INF/resources/login/assets/urls.js");

module.exports = function fixtureUrls(origin = "https://repo.example", mount = "") {
  return createUrls(origin, origin + mount + "/login/assets/urls.js?v=1");
};
