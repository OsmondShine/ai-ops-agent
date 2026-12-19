package com.example.aiops.controller;

import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRegistry;
import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.security.PermissionGuard;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/tools")
public class ToolCatalogController {

    private final ToolRegistry registry;
    private final OpsCallerContextProvider callers;
    private final PermissionGuard permissions;

    public ToolCatalogController(ToolRegistry registry,OpsCallerContextProvider callers,PermissionGuard permissions) {
        this.registry = registry; this.callers=callers; this.permissions=permissions;
    }

    @GetMapping
    public List<ToolDescriptor> listTools() {
        permissions.require(callers.current(), "OPS_TOOL_CATALOG_READ");
        return registry.descriptors();
    }
}
