package com.openminis.app.codemode

/**
 * First connector: GitHub, exposed to agent code as `minis:connectors/github`.
 *
 * The integration platform behind it (managed OAuth, token refresh, API
 * proxy) is an implementation detail behind the host bridge and is not
 * exposed to agent code. Backend locked in 2026-12-07: Pipedream Connect
 * (managed auth with official OAuth clients, API proxy, remote MCP; free
 * dev tier for solo use). Riley requires managed OAuth and ruled out
 * bring-your-own-OAuth-app platforms. Dispatch path:
 *
 *   code mode -> host bridge -> VM-side connector service
 *     (holds the Pipedream client credentials) -> Pipedream Connect
 *     proxy/actions -> GitHub
 *
 * Provider credentials must not live in the Android app or the sandbox; only
 * the VM-side connector service holds them. Definition only for now — real
 * dispatch lands with the connector service.
 */
object GithubConnectorModule {

    val schema = ModuleSchema(
        specifier = "minis:connectors/github",
        description = "GitHub repositories, issues and pull requests.",
        methods = listOf(
            ModuleMethod(
                name = "listRepos",
                description = "List repositories for the connected account.",
                params = listOf(ModuleParam("perPage", ParamType.NUMBER, required = false)),
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "getRepo",
                description = "Get one repository.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                ),
                returns = ParamType.OBJECT,
            ),
            ModuleMethod(
                name = "listIssues",
                description = "List issues in a repository.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("state", ParamType.STRING, required = false, description = "open, closed or all."),
                ),
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "getIssue",
                description = "Get one issue.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("issueNumber", ParamType.NUMBER),
                ),
                returns = ParamType.OBJECT,
            ),
            ModuleMethod(
                name = "listPullRequests",
                description = "List pull requests in a repository.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("state", ParamType.STRING, required = false, description = "open, closed or all."),
                ),
                returns = ParamType.ARRAY,
            ),
            ModuleMethod(
                name = "getPullRequest",
                description = "Get one pull request.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("pullNumber", ParamType.NUMBER),
                ),
                returns = ParamType.OBJECT,
            ),
            ModuleMethod(
                name = "createIssue",
                description = "Create an issue in a repository.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("title", ParamType.STRING),
                    ModuleParam("body", ParamType.STRING, required = false),
                ),
                returns = ParamType.OBJECT,
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "createIssueComment",
                description = "Comment on an issue or pull request.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("issueNumber", ParamType.NUMBER),
                    ModuleParam("body", ParamType.STRING),
                ),
                returns = ParamType.OBJECT,
                access = Access.WRITE,
            ),
            ModuleMethod(
                name = "createPullRequest",
                description = "Open a pull request.",
                params = listOf(
                    ModuleParam("owner", ParamType.STRING),
                    ModuleParam("repo", ParamType.STRING),
                    ModuleParam("title", ParamType.STRING),
                    ModuleParam("head", ParamType.STRING, description = "Branch with the changes."),
                    ModuleParam("base", ParamType.STRING, description = "Branch to merge into."),
                    ModuleParam("body", ParamType.STRING, required = false),
                ),
                returns = ParamType.OBJECT,
                access = Access.WRITE,
            ),
        ),
    )
}
