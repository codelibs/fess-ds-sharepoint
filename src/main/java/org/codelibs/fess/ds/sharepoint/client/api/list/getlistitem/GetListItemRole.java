/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.sharepoint.client.api.list.getlistitem;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.fess.ds.sharepoint.client.api.SharePointApi;
import org.codelibs.fess.ds.sharepoint.client.exception.SharePointClientException;
import org.codelibs.fess.ds.sharepoint.client.oauth.OAuth;
import org.codelibs.fess.util.DocumentUtil;

/**
 * API class for retrieving SharePoint list item role assignments.
 * This class handles REST API calls to get role assignment information for a specific list item,
 * including users, SharePoint groups, and security groups that have access to the item.
 */
public class GetListItemRole extends SharePointApi<GetListItemRoleResponse> {
    private static final Logger logger = LogManager.getLogger(GetListItemRole.class);

    private static final String PAGING_PARAM = "%24skip={{start}}&%24top={{num}}";
    private static final int PAGE_SISE = 200;

    /**
     * Upper bound on the number of member pages fetched for one SharePoint group. A server that
     * ignores the paging parameters would otherwise keep returning the same full page forever.
     */
    private static final int MAX_MEMBER_PAGES = 100;

    /**
     * Upper bound on the number of pages the role assignment listing may fetch, for the same
     * reason as {@link #MAX_MEMBER_PAGES}. At {@link #PAGE_SISE} assignments per request it allows
     * 20,000 role assignments on a single item.
     */
    private static final int MAX_PAGES = 100;

    /** The ViewListItems bit of the lower 32 bits of a permission mask. */
    private static final long VIEW_LIST_ITEMS = 0x1L;

    private String listId = null;
    private String itemId = null;
    private Map<String, GetListItemRoleResponse.SharePointGroup> sharePointGroupCache = null;

    /**
     * Constructs a new GetListItemRole instance.
     *
     * @param client the HTTP client for making requests
     * @param siteUrl the SharePoint site URL
     * @param oAuth the OAuth authentication object
     */
    public GetListItemRole(final CloseableHttpClient client, final String siteUrl, final OAuth oAuth) {
        super(client, siteUrl, oAuth);
    }

    /**
     * Sets the list ID and item ID for the role assignments to retrieve.
     *
     * @param listId the GUID of the SharePoint list
     * @param itemId the ID of the list item
     * @return this GetListItemRole instance for method chaining
     */
    public GetListItemRole setId(final String listId, final String itemId) {
        this.listId = listId;
        this.itemId = itemId;
        return this;
    }

    /**
     * Sets the SharePoint group cache to improve performance by avoiding duplicate API calls.
     *
     * @param sharePointGroupCache a map of SharePoint groups keyed by principal ID
     * @return this GetListItemRole instance for method chaining
     */
    public GetListItemRole setSharePointGroupCache(final Map<String, GetListItemRoleResponse.SharePointGroup> sharePointGroupCache) {
        this.sharePointGroupCache = sharePointGroupCache;
        return this;
    }

    @Override
    public GetListItemRoleResponse execute() {
        if (listId == null || itemId == null) {
            throw new SharePointClientException("listId/itemId is required.");
        }
        final GetListItemRoleResponse response = new GetListItemRoleResponse();
        final List<Map<String, Object>> values = new ArrayList<>();
        int start = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            final List<Map<String, Object>> pageValues = getRoleAssignmentPage(start, PAGE_SISE);
            if (pageValues.isEmpty()) {
                break;
            }
            start += PAGE_SISE;
            values.addAll(pageValues);
            if (pageValues.size() < PAGE_SISE) {
                break;
            }
            if (page == MAX_PAGES - 1) {
                logger.warn("Stopped listing the role assignments of item {} after {} pages; the listing may be truncated.", itemId,
                        MAX_PAGES);
            }
        }
        addRoleAssignments(values, response);
        return response;
    }

    /**
     * Fetches and resolves one page of the item's role assignments.
     *
     * <p>{@link #execute()} no longer calls this method: it now tells an empty raw page (the true
     * end of the listing) apart from a page that is merely empty after {@link
     * #isLimitedAccessOnly} filtering, by fetching raw pages with {@link
     * #getRoleAssignmentPage(int, int)} directly and resolving them with {@link
     * #addRoleAssignments(List, GetListItemRoleResponse)} only once the whole raw listing is
     * collected. This method is kept, unchanged in behavior, because it is {@code protected} and
     * therefore part of this class's contract for subclasses and external callers.
     *
     * @param start the starting index for pagination
     * @param num the number of items to retrieve
     * @return a GetListItemRoleResponse containing the resolved role assignments for this page
     */
    protected GetListItemRoleResponse executeInternal(final int start, final int num) {
        final GetListItemRoleResponse r = new GetListItemRoleResponse();
        addRoleAssignments(getRoleAssignmentPage(start, num), r);
        return r;
    }

    /**
     * Fetches one page of the item's role assignments, as returned by the server.
     *
     * <p>The listing ends on this raw page rather than on what survives
     * {@link #isLimitedAccessOnly}: a whole page of Limited Access assignments is routine on a
     * list with broken inheritance, and treating it as the end of the listing dropped every role
     * assignment on the pages after it.
     *
     * @param start the starting index for pagination
     * @param num the number of assignments to retrieve
     * @return the role assignments on this page, unfiltered
     */
    private List<Map<String, Object>> getRoleAssignmentPage(final int start, final int num) {
        final String buildUrl = buildRoleAssignmentsUrl() + "?" + getPagingParam(start, num) + "&%24expand=RoleDefinitionBindings,Member";
        if (logger.isDebugEnabled()) {
            logger.debug("buildUrl: {}", buildUrl);
        }
        final HttpGet httpGet = new HttpGet(buildUrl);
        final JsonResponse jsonResponse = doJsonRequest(httpGet);
        final Map<String, Object> bodyMap = jsonResponse.getBodyAsMap();
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> values = (List<Map<String, Object>>) bodyMap.get("value");
        return values;
    }

    /**
     * Resolves the principals named by the given role assignments and adds them to the response.
     *
     * @param values the role assignments to resolve, as returned by the server
     * @param response the response to add the resolved principals to
     */
    private void addRoleAssignments(final List<Map<String, Object>> values, final GetListItemRoleResponse response) {
        values.stream().filter(value -> !isLimitedAccessOnly(value)).forEach(value -> {
            final String principalId = value.get("PrincipalId").toString();
            final GetListItemRoleResponse.SharePointGroup cachedGroup = getCachedSharePointGroup(principalId);
            if (cachedGroup != null) {
                response.addSharePointGroup(cachedGroup);
                return;
            }
            final Map<String, Object> memberResponseMap = resolveMember(principalId, value);
            final String id = DocumentUtil.getValue(memberResponseMap, "Id", String.class);
            final int principalType = DocumentUtil.getValue(memberResponseMap, "PrincipalType", Integer.class, 0);
            switch (principalType) {
            case 1:
                // User
                final GetListItemRoleResponse.User user =
                        new GetListItemRoleResponse.User(id, DocumentUtil.getValue(memberResponseMap, "Title", String.class),
                                DocumentUtil.getValue(memberResponseMap, "LoginName", String.class));
                response.addUser(user);
                break;
            case 4:
                // Security Group
                final GetListItemRoleResponse.SecurityGroup securityGroup =
                        new GetListItemRoleResponse.SecurityGroup(id, DocumentUtil.getValue(memberResponseMap, "Title", String.class),
                                DocumentUtil.getValue(memberResponseMap, "LoginName", String.class));
                response.addSecurityGroup(securityGroup);
                break;
            case 8:
                final GetListItemRoleResponse.SharePointGroup sharePointGroup =
                        new GetListItemRoleResponse.SharePointGroup(id, DocumentUtil.getValue(memberResponseMap, "Title", String.class));
                cacheAndFillSharePointGroup(principalId, sharePointGroup, id);
                response.addSharePointGroup(sharePointGroup);
                break;
            default:
                break;
            }
        });
    }

    /**
     * Resolves the principal named by one role assignment entry to its member's fields.
     *
     * <p>The role assignment listing is fetched with {@code $expand=Member}, so a server that
     * honors it nests the member's fields directly under {@code "Member"} in the entry and this
     * needs no extra request. A server that does not expand it - an older server, or one that
     * simply leaves the property out - has no such nested object here, and the member is instead
     * fetched with the per-principal request this expansion was meant to replace.
     *
     * @param principalId the principal ID of the role assignment
     * @param value the role assignment entry, as returned by the server
     * @return the resolved member's fields
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> resolveMember(final String principalId, final Map<String, Object> value) {
        final Object member = value.get("Member");
        if (member instanceof Map) {
            return (Map<String, Object>) member;
        }
        final String buildMemberUrl = buildMemberUrl(itemId, principalId);
        if (logger.isDebugEnabled()) {
            logger.debug("buildMemberUrl: {}", buildMemberUrl);
        }
        final HttpGet memberRequest = new HttpGet(buildMemberUrl);
        final JsonResponse memberResponse = doJsonRequest(memberRequest);
        return memberResponse.getBodyAsMap();
    }

    /**
     * Builds the base URL for list-related API calls.
     *
     * @return the base URL for the list API
     */
    protected String buildBaseUrl() {
        return siteUrl + "/_api/Web/Lists(guid'" + listId + "')/";
    }

    /**
     * Builds the URL for retrieving role assignments of the list item.
     *
     * @return the complete URL for role assignments API
     */
    protected String buildRoleAssignmentsUrl() {
        return buildBaseUrl() + "Items(" + itemId + ")/RoleAssignments";
    }

    /**
     * Builds the URL for retrieving member information by principal ID.
     *
     * @param itemId the ID of the list item
     * @param principalId the principal ID of the member
     * @return the complete URL for member API
     */
    protected String buildMemberUrl(final String itemId, final String principalId) {
        return buildBaseUrl() + "Items(" + itemId + ")/RoleAssignments/GetByPrincipalId(" + principalId + ")/Member";
    }

    /**
     * Builds the URL for retrieving users in a SharePoint group.
     *
     * @param memberId the ID of the SharePoint group
     * @return the complete URL for group users API
     */
    protected String buildUsersUrl(final String memberId) {
        return siteUrl + "/_api/Web/SiteGroups/GetById(" + memberId + ")/Users";
    }

    /**
     * Gets the pagination parameters for API calls.
     *
     * @param start the starting index
     * @param num the number of items to retrieve
     * @return the pagination parameter string
     */
    protected String getPagingParam(final int start, final int num) {
        return PAGING_PARAM.replace("{{start}}", String.valueOf(start)).replace("{{num}}", String.valueOf(num));
    }

    @SuppressWarnings("unchecked")
    boolean isLimitedAccessOnly(final Map<String, Object> roleAssignment) {
        final List<Map<String, Object>> bindings = (List<Map<String, Object>>) roleAssignment.get("RoleDefinitionBindings");
        if (bindings == null || bindings.isEmpty()) {
            return true;
        }
        for (final Map<String, Object> binding : bindings) {
            final Object roleTypeKindObj = binding.get("RoleTypeKind");
            if (roleTypeKindObj != null) {
                final int roleTypeKind = (roleTypeKindObj instanceof Number) ? ((Number) roleTypeKindObj).intValue()
                        : Integer.parseInt(roleTypeKindObj.toString());
                final Object permissions = binding.get("BasePermissions");
                final Object low = permissions instanceof Map ? ((Map<String, Object>) permissions).get("Low") : null;
                if (grantsRead(roleTypeKind, low)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns whether one permission level lets its principal read items.
     *
     * <p>The built-in levels above Guest do. A custom level has {@code RoleTypeKind} 0, so its
     * permission mask decides: it must include ViewListItems. Guest (1, Limited Access) never does.
     *
     * @param roleTypeKind the RoleTypeKind of the permission level
     * @param lowPermissions the Low part of its BasePermissions, as a number or a numeric string
     * @return true if the permission level grants read access
     */
    protected static boolean grantsRead(final int roleTypeKind, final Object lowPermissions) {
        if (roleTypeKind > 1) {
            return true;
        }
        if (roleTypeKind != 0 || lowPermissions == null) {
            return false;
        }
        try {
            return (Long.parseLong(lowPermissions.toString().trim()) & VIEW_LIST_ITEMS) != 0;
        } catch (final NumberFormatException e) {
            logger.warn("Unreadable BasePermissions value: {}", lowPermissions, e);
            return false;
        }
    }

    /**
     * Builds a SharePointGroup object with its nested users and groups.
     *
     * <p>This class now creates the group and calls {@link #fillSharePointGroup} itself so that
     * the group reaches the cache before its members are read. The method is kept because the
     * SharePoint 2013 API overrides it and calls it in place of that split.
     *
     * @param id the ID of the SharePoint group
     * @param title the title of the SharePoint group
     * @return a fully populated SharePointGroup object
     */
    protected GetListItemRoleResponse.SharePointGroup buildSharePointGroup(final String id, final String title) {
        // SharePointGroup
        final GetListItemRoleResponse.SharePointGroup sharePointGroup = new GetListItemRoleResponse.SharePointGroup(id, title);
        fillSharePointGroup(sharePointGroup, id);
        return sharePointGroup;
    }

    /**
     * Returns the group already cached under the given key, or null if there is none (or no cache
     * at all).
     *
     * <p>Reads the cache under the one monitor described in
     * {@link #cacheAndFillSharePointGroup}, which is what makes a cache hit mean a <em>complete</em>
     * group: the entry is published before its members are read, so a reader that did not take the
     * monitor could be handed a group whose member lists another thread is still appending to.
     *
     * @param cacheKey the key to look up
     * @return the cached group, or null
     */
    private GetListItemRoleResponse.SharePointGroup getCachedSharePointGroup(final String cacheKey) {
        if (sharePointGroupCache == null) {
            return null;
        }
        synchronized (sharePointGroupCache) {
            return sharePointGroupCache.get(cacheKey);
        }
    }

    /**
     * Registers a still-empty SharePoint group in the cache and then reads its members into it.
     *
     * <p>The group has to reach the cache before the descent, because SharePoint lets groups
     * contain each other and the cache is what cuts the cycle. It must not stay there if the
     * descent fails: the cache is shared by the whole crawl, and the crawler retries a failed
     * crawl with that same cache, so a half-read group left behind would be handed to the retry
     * and to every later item the group protects, each of them silently indexed without any of
     * this group's permissions. Removing the entry costs one rebuild; keeping it costs the roles.
     *
     * <p><b>Why one monitor, on the cache map itself.</b> The publish-before-descent above is
     * exactly what a second crawl thread must not observe: it would find the entry, take it as a
     * finished group, and index its items with none of that group's permissions - and the descent
     * fills the group through plain {@link java.util.ArrayList} appends, which are not safe to read
     * concurrently anyway. Holding one monitor - the cache itself - across publish <em>and</em>
     * fill, and taking that same monitor for every read of the cache
     * ({@link #getCachedSharePointGroup}), means a thread either builds the group itself or waits
     * and gets it complete. The monitor is reentrant, so the descent still sees the partially
     * published entry it needs to break a membership cycle, and there is only ever one lock, so
     * there is no ordering to deadlock on.
     *
     * <p>The two obvious "improvements" are both wrong here. <b>Per-key locks</b> deadlock on
     * cyclic membership: group A's thread holds A and waits for B while group B's thread holds B
     * and waits for A - the very cycle the publish-before-descent exists to survive. A
     * <b>{@link java.util.concurrent.CompletableFuture}-based cache</b> deadlocks on the same
     * cycle for the same reason, with the added twist that the thread would wait on its own
     * unfinished future when a group transitively contains itself. The cost of the single monitor
     * is that the first read of any one group is serialized across crawl threads; every later
     * reference to it is a map lookup.
     *
     * @param cacheKey the key this group is cached under
     * @param sharePointGroup the group to register and populate
     * @param id the ID of the SharePoint group, used to read its members
     */
    private void cacheAndFillSharePointGroup(final String cacheKey, final GetListItemRoleResponse.SharePointGroup sharePointGroup,
            final String id) {
        if (sharePointGroupCache == null) {
            fillSharePointGroup(sharePointGroup, id);
            return;
        }
        synchronized (sharePointGroupCache) {
            sharePointGroupCache.put(cacheKey, sharePointGroup);
            try {
                fillSharePointGroup(sharePointGroup, id);
            } catch (final RuntimeException e) {
                sharePointGroupCache.remove(cacheKey);
                throw e;
            }
        }
    }

    /**
     * Fetches the members of a SharePoint group and adds them to it.
     *
     * <p>Split out from {@link #buildSharePointGroup(String, String)} so that a caller can put the
     * still-empty group into {@code sharePointGroupCache} before descending into its members. A
     * SharePoint group may contain another group that contains the first one again, and the cache
     * is the only thing that stops that cycle, so an entry added after the descent is added too
     * late to help.
     *
     * @param sharePointGroup the group to populate
     * @param id the ID of the SharePoint group
     */
    private void fillSharePointGroup(final GetListItemRoleResponse.SharePointGroup sharePointGroup, final String id) {
        final List<Map<String, Object>> usersList = new ArrayList<>();
        int start = 0;
        for (int page = 0; page < MAX_MEMBER_PAGES; page++) {
            final String buildUsersUrl = buildUsersUrl(id) + "?" + getPagingParam(start, PAGE_SISE);
            if (logger.isDebugEnabled()) {
                logger.debug("buildUsersUrl: {}", buildUsersUrl);
            }
            final HttpGet usersRequest = new HttpGet(buildUsersUrl);
            final JsonResponse usersResponse = doJsonRequest(usersRequest);
            final Map<String, Object> usersResponseMap = usersResponse.getBodyAsMap();
            @SuppressWarnings("unchecked")
            final List<Map<String, Object>> users = (List<Map<String, Object>>) usersResponseMap.get("value");
            if (users == null || users.isEmpty()) {
                break;
            }
            start += PAGE_SISE;
            usersList.addAll(users);
            if (users.size() < PAGE_SISE) {
                break;
            }
            if (page == MAX_MEMBER_PAGES - 1) {
                logger.warn("Stopped listing the members of SharePoint group {} after {} pages; the listing may be truncated.", id,
                        MAX_MEMBER_PAGES);
            }
        }
        usersList.forEach(user -> {
            final String userId = DocumentUtil.getValue(user, "Id", String.class);
            final String userTitle = DocumentUtil.getValue(user, "Title", String.class);
            final String loginName = DocumentUtil.getValue(user, "LoginName", String.class);
            final int userPrincipalType = DocumentUtil.getValue(user, "PrincipalType", Integer.class, 0);
            switch (userPrincipalType) {
            case 1:
                // user
                final GetListItemRoleResponse.User userUser = new GetListItemRoleResponse.User(userId, userTitle, loginName);
                sharePointGroup.addUser(userUser);
                break;
            case 4:
                // Security Group
                final GetListItemRoleResponse.SecurityGroup securityGroup =
                        new GetListItemRoleResponse.SecurityGroup(userId, userTitle, loginName);
                sharePointGroup.addSecurityGroup(securityGroup);
                break;
            case 8:
                // SharePoint Group
                final GetListItemRoleResponse.SharePointGroup cachedGroup = getCachedSharePointGroup(userId);
                if (cachedGroup != null) {
                    sharePointGroup.addSharePointGroup(cachedGroup);
                } else {
                    final GetListItemRoleResponse.SharePointGroup userSharePointGroup =
                            new GetListItemRoleResponse.SharePointGroup(userId, userTitle);
                    cacheAndFillSharePointGroup(userId, userSharePointGroup, userId);
                    sharePointGroup.addSharePointGroup(userSharePointGroup);
                }
                break;
            default:
                break;
            }
        });
    }
}
