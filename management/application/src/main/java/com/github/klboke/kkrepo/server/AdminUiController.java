package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.server.config.ApplicationUrls;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.servlet.view.RedirectView;

@Controller
public class AdminUiController {
  // Without a fragment, so the browser keeps the one of a Nexus link such as /#browse/search=...
  private static final String BROWSE = "/browse/";
  private static final String BROWSE_WELCOME = "/browse/#browse/welcome";
  private static final String AUTH_REQUIRED_WELCOME = "/browse/?login=1#browse/welcome";
  private static final Resource ADMIN_INDEX =
      new ClassPathResource("META-INF/resources/admin/index.html");

  private final SecurityAuthenticationService authenticationService;
  private final SecurityManagementService securityService;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;

  public AdminUiController(
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService,
      ForwardedHeaderPolicy forwardedHeaderPolicy) {
    this.authenticationService = authenticationService;
    this.securityService = securityService;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
  }

  @GetMapping("/")
  public String index(HttpServletRequest request) {
    return redirect(request, BROWSE);
  }

  // Both entry points resolve their shared assets relative to the workspace directory.
  @GetMapping("/{workspace:admin|browse}")
  public RedirectView workspace(@PathVariable("workspace") String workspace, HttpServletRequest request) {
    String path = ApplicationUrls.path(request, "/" + workspace + "/");
    RedirectView redirect = new RedirectView(forwardedHeaderPolicy.redirectLocation(request, path));
    redirect.setPropagateQueryParams(true);
    return redirect;
  }

  @GetMapping({"/admin/", "/admin/index.html"})
  public Object admin(HttpServletRequest request) {
    AuthenticatedSubject subject = authenticationService.authenticate(request).orElse(null);
    if (subject == null) {
      return redirect(request, AUTH_REQUIRED_WELCOME);
    }
    boolean allowed = securityService.decide(subject.permissionSubject(), "nexus:*").allowed()
        || securityService.decide(subject.permissionSubject(), "nexus:security-scanning:read").allowed()
        || securityService.decide(subject.permissionSubject(), "nexus:settings:read").allowed()
        || java.util.List.of("read", "create", "update", "delete").stream().anyMatch(action ->
            securityService.decide(subject.permissionSubject(), "nexus:selectors:" + action).allowed());
    if (!allowed) {
      return redirect(request, BROWSE_WELCOME);
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject);
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_HTML)
        .cacheControl(CacheControl.noCache())
        .body(ADMIN_INDEX);
  }

  private String redirect(HttpServletRequest request, String path) {
    if (!forwardedHeaderPolicy.trusted(request)) {
      return "redirect:" + path;
    }
    return "redirect:" + forwardedHeaderPolicy.redirectLocation(
        request, ApplicationUrls.path(request, path));
  }
}
