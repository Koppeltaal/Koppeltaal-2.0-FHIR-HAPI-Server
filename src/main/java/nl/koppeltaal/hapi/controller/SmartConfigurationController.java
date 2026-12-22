package nl.koppeltaal.hapi.controller;

import nl.koppeltaal.hapi.config.SmartConfigurationProperties;
import nl.koppeltaal.hapi.dto.SmartConfigurationDto;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SmartConfigurationController {

  private final SmartConfigurationDto smartConfigurationDto;

  public SmartConfigurationController(SmartConfigurationProperties smartConfigurationProperties) {
    this.smartConfigurationDto = new SmartConfigurationDto(smartConfigurationProperties);
  }

  @CrossOrigin(origins = "*")
  @GetMapping(value = "/smart-configuration", headers = "Accept=*/*")
  public ResponseEntity<SmartConfigurationDto> getSmartConfiguration() {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(smartConfigurationDto);
  }
}
