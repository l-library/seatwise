package com.seatwise.facility;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class SeatLayoutController {

    private final SeatLayoutService service;

    public SeatLayoutController(SeatLayoutService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/zones/{zoneId}/layout")
    public SeatLayoutService.Layout get(@PathVariable String zoneId, HttpServletRequest request) {
        Auth.require(request);
        return service.get(zoneId);
    }

    @GetMapping("/api/v1/zones/{zoneId}/layout/image")
    public ResponseEntity<byte[]> image(
            @PathVariable String zoneId, @RequestParam long version, HttpServletRequest request) {
        Auth.require(request);
        SeatLayoutService.Image image = service.image(zoneId, version);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.info().mediaType()))
                .header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(image.bytes());
    }

    @PostMapping(value = "/api/v1/admin/zones/{zoneId}/layout", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SeatLayoutService.Layout> save(
            @PathVariable String zoneId,
            @RequestParam("layout") String layout,
            @RequestParam(value = "image", required = false) MultipartFile image,
            @RequestHeader("Idempotency-Key") String key,
            HttpServletRequest request) {
        String actor = Auth.requireRole(request, Auth.Role.ADMIN).id();
        return service.save(zoneId, layout, image, key, actor);
    }
}
