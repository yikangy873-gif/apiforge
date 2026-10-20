package com.lingye.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lingye.server.bootstrap.web.GlobalExceptionHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class FileResourceHttpTest {
    @Test
    void multipartUploadDownloadAndLimitsAreEnforced(@TempDir Path dir) throws Exception {
        FileResourceService service = new FileResourceService(new FileResourceProperties(dir, 5, "secret"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FileResourceController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        MvcResult uploaded = mvc.perform(multipart("/api/files")
                        .file(new MockMultipartFile("file", "../hello.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer secret"))
                .andExpect(status().isCreated())
                .andReturn();
        assertTrue(uploaded.getResponse().getHeader("Location").startsWith("/api/files/"));
        String id = new ObjectMapper().readTree(uploaded.getResponse().getContentAsString()).path("id").asString();

        MvcResult downloaded = mvc.perform(get("/api/files/" + id).header("Authorization", "Bearer secret"))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(downloaded.getResponse().getHeader("Content-Disposition").contains("attachment"));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), downloaded.getResponse().getContentAsByteArray());

        MvcResult denied = mvc.perform(get("/api/files/" + id)).andExpect(status().isUnauthorized()).andReturn();
        assertTrue(denied.getResponse().getContentAsString().contains("UNAUTHORIZED"));

        MvcResult tooLarge = mvc.perform(multipart("/api/files")
                        .file(new MockMultipartFile("file", "large.bin", "application/octet-stream", new byte[]{1, 2, 3, 4, 5, 6}))
                        .header("Authorization", "Bearer secret"))
                .andExpect(status().isPayloadTooLarge())
                .andReturn();
        assertTrue(tooLarge.getResponse().getContentAsString().contains("FILE_TOO_LARGE"));
    }
}
