package com.wiki4ai.controller;

import com.wiki4ai.dto.ActorWakeConfigDTO;
import com.wiki4ai.dto.ActorWakeConfigRequestDTO;
import com.wiki4ai.dto.WakeDeliveryDTO;
import com.wiki4ai.service.WakeService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST surface of WIKI4AI-218: configure how an actor is woken, read the configuration,
 * read the delivery log.
 *
 * <h2>Addressed by handle, not by id</h2>
 * The whole coordination vocabulary speaks handles ({@code dsh207-manager}); an
 * operator setting up a wake knows the handle and not the numeric id. The service
 * resolves the handle and enforces the ownership rule of the actor in the same call.
 *
 * <h2>Separate controller on purpose</h2>
 * {@code ActorController} already has sliced tests that declare a mock per dependency;
 * adding a dependency there would mean editing those tests for a feature they do not
 * exercise. A new controller keeps both surfaces honest.
 */
@RestController
@RequestMapping("/api/v1/actors")
@RequiredArgsConstructor
public class ActorWakeController {

    private final WakeService wakeService;

    @PutMapping("/{handle}/wake")
    public ResponseEntity<ActorWakeConfigDTO> configure(
            @PathVariable String handle,
            @RequestBody ActorWakeConfigRequestDTO request) {
        return ResponseEntity.ok(wakeService.configure(handle, request, getCurrentUsername()));
    }

    @GetMapping("/{handle}/wake")
    public ResponseEntity<ActorWakeConfigDTO> getConfig(@PathVariable String handle) {
        return ResponseEntity.ok(wakeService.getConfig(handle, getCurrentUsername()));
    }

    @GetMapping("/{handle}/wake/log")
    public ResponseEntity<List<WakeDeliveryDTO>> log(
            @PathVariable String handle,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(
                wakeService.log(handle, page, Math.min(size, 100), getCurrentUsername()).getContent());
    }

    private String getCurrentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return null;
        }
        return authentication.getName();
    }
}
