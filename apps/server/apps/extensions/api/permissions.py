"""Contract declarations; owner/admin authority or webhook HMAC is enforced on every request."""

from core.api.scopes import Operation

PREVIEW_WORKSPACE_IMPORT = Operation("POST", "previewWorkspaceImport", "workspace_import:act")
EXECUTE_WORKSPACE_IMPORT = Operation("POST", "executeWorkspaceImport", "workspace_import:create")
LIST_COEXISTENCE_BRIDGES = Operation("GET", "listCoexistenceBridges", "coexistence_bridge:read")
CREATE_COEXISTENCE_BRIDGE = Operation(
    "POST", "createCoexistenceBridge", "coexistence_bridge:create"
)
REVOKE_COEXISTENCE_BRIDGE = Operation(
    "DELETE", "revokeCoexistenceBridge", "coexistence_bridge:delete"
)
RECEIVE_COEXISTENCE_EVENT = Operation("POST", "receiveCoexistenceEvent", "coexistence_bridge:act")

LIST_MARKETPLACE_EXTENSIONS = Operation(
    "GET", "listMarketplaceExtensions", "extension_marketplace:read"
)
PUBLISH_MARKETPLACE_EXTENSION = Operation(
    "POST", "publishMarketplaceExtension", "extension_marketplace:create"
)
CHECKOUT_MARKETPLACE_EXTENSION = Operation(
    "POST", "checkoutMarketplaceExtension", "extension_marketplace:act"
)
INSTALL_MARKETPLACE_EXTENSION = Operation(
    "POST", "installMarketplaceExtension", "extension_marketplace:act"
)
INVOKE_CHANNEL_WIDGET_ACTION = Operation(
    "POST", "invokeChannelWidgetAction", "extension_widget:act"
)

LIST_AGENT_PRINCIPALS = Operation("GET", "listAgentPrincipals", "agent_principal:read")
CREATE_AGENT_PRINCIPAL = Operation("POST", "createAgentPrincipal", "agent_principal:create")
ROTATE_AGENT_PRINCIPAL = Operation("POST", "rotateAgentPrincipal", "agent_principal:act")
REVOKE_AGENT_PRINCIPAL = Operation("DELETE", "revokeAgentPrincipal", "agent_principal:delete")
SEND_AGENT_PRINCIPAL_MESSAGE = Operation("POST", "sendAgentPrincipalMessage", "agent_principal:act")
LIST_COMMUNITY_AUTOMATION_RULES = Operation(
    "GET", "listCommunityAutomationRules", "community_automation:read"
)
CREATE_COMMUNITY_AUTOMATION_RULE = Operation(
    "POST", "createCommunityAutomationRule", "community_automation:create"
)
UPDATE_COMMUNITY_AUTOMATION_RULE = Operation(
    "PATCH", "updateCommunityAutomationRule", "community_automation:update"
)
REVOKE_COMMUNITY_AUTOMATION_RULE = Operation(
    "DELETE", "revokeCommunityAutomationRule", "community_automation:delete"
)
EVALUATE_COMMUNITY_AUTOMATION_RULES = Operation(
    "POST", "evaluateCommunityAutomationRules", "community_automation:act"
)
