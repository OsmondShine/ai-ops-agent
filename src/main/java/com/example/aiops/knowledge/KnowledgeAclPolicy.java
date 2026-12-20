package com.example.aiops.knowledge;
import com.example.aiops.context.ToolExecutionContext;
import java.util.List;
public final class KnowledgeAclPolicy {
    private KnowledgeAclPolicy() {}
    public static boolean visible(List<String> requiredPermissions, List<String> allowedUserIds,
                                  String documentEnvironment, String documentService, ToolExecutionContext caller) {
        if (caller == null || !caller.environment().equals(documentEnvironment)) return false;
        if (documentService != null && !documentService.isBlank() && !caller.allowedServices().contains(documentService)) return false;
        if (requiredPermissions != null && !caller.permissions().containsAll(requiredPermissions)) return false;
        return allowedUserIds == null || allowedUserIds.isEmpty() || allowedUserIds.contains(caller.userId());
    }
}
