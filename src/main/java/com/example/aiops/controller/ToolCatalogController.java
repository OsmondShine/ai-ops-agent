package com.example.aiops.controller;

import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRegistry;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/tools")
public class ToolCatalogController {

    private final ToolRegistry registry;

    public ToolCatalogController(ToolRegistry registry) {
        this.registry = registry;
    }

    @GetMapping
    public List<ToolDescriptor> listTools() {
        return registry.descriptors();
    }
}
