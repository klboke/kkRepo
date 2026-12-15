package com.github.klboke.kkrepo.server.offload;

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RegisterReflectionForBinding({
    DownloadOffloadSettings.Command.class,
    DownloadOffloadSettings.Method.class,
    DownloadOffloadSettings.Store.class,
    DownloadOffloadSettings.View.class
})
@RestController
@RequestMapping("/internal/download-offload")
public class DownloadOffloadController {
  private final DownloadOffloadSettings settings;

  public DownloadOffloadController(DownloadOffloadSettings settings) {
    this.settings = settings;
  }

  @GetMapping
  public DownloadOffloadSettings.View read() {
    return settings.read();
  }

  @PutMapping
  public DownloadOffloadSettings.View save(@RequestBody DownloadOffloadSettings.Command command) {
    return settings.save(command);
  }
}
