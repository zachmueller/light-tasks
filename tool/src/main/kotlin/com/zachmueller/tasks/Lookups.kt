package com.zachmueller.tasks

import kotlinx.serialization.Serializable
import java.util.Locale

/*
 * Pure, Android-free: the lists the add form picks from (unit-tested in LookupsTest). Fetched
 * with one `POST /sync` alongside every list refresh and cached in DataStore, so the form works
 * offline with whatever was last fetched.
 */

/** Projects, sections, labels and collaborators, with archived and deleted ones already dropped. */
@Serializable
data class Lookups(
    val projects: List<TodoistProject> = emptyList(),
    val sections: List<TodoistSection> = emptyList(),
    val labels: List<TodoistLabel> = emptyList(),
    val collaborators: List<TodoistCollaborator> = emptyList(),
    val collaboratorStates: List<TodoistCollaboratorState> = emptyList(),
    val user: TodoistUser? = null,
) {
    val projectNames: Map<String, String> get() = projects.associate { it.id to it.name }

    /** Projects as Todoist lists them: Inbox first, then each project followed by its sub-projects. */
    fun orderedProjects(): List<ProjectEntry> {
        val ids = projects.map { it.id }.toSet()
        // a sub-project whose parent is gone (archived) shows at the top level
        val children = projects.groupBy { it.parentId?.takeIf { parent -> parent in ids } }
        val out = mutableListOf<ProjectEntry>()
        fun walk(parentId: String?, depth: Int) {
            children[parentId].orEmpty()
                .sortedWith(compareByDescending<TodoistProject> { it.inboxProject }.thenBy { it.childOrder })
                .forEach {
                    out += ProjectEntry(it, depth)
                    walk(it.id, depth + 1)
                }
        }
        walk(null, 0)
        return out
    }

    fun sectionsOf(projectId: String?): List<TodoistSection> =
        if (projectId == null) emptyList() else sections.filter { it.projectId == projectId }.sortedBy { it.sectionOrder }

    /** People a task in [projectId] can be assigned to: the user first, then the others by name. */
    fun assigneesOf(projectId: String?): List<TodoistCollaborator> {
        val project = projects.firstOrNull { it.id == projectId } ?: return emptyList()
        if (!project.isShared) return emptyList()
        val members = collaboratorStates
            .filter { it.projectId == project.id && it.state == "active" && !it.isDeleted }
            .map { it.userId }
            .toSet()
        val byId = collaborators.associateBy { it.id }
        val me = user?.let { byId[it.id] ?: TodoistCollaborator(id = it.id, fullName = it.fullName) }
        val others = members.filter { it != me?.id }.mapNotNull { byId[it] }
            .sortedBy { it.fullName.lowercase(Locale.US) }
        return listOfNotNull(me) + others
    }

    fun labelNames(): List<String> = labels.sortedBy { it.itemOrder }.map { it.name }

    fun project(id: String?): TodoistProject? = projects.firstOrNull { it.id == id }

    fun section(id: String?): TodoistSection? = sections.firstOrNull { it.id == id }

    fun collaborator(id: String?): TodoistCollaborator? =
        collaborators.firstOrNull { it.id == id } ?: user?.takeIf { it.id == id }?.let { TodoistCollaborator(it.id, it.fullName) }

    companion object {
        fun from(sync: SyncResponse) = Lookups(
            projects = sync.projects.filter { !it.isArchived && !it.isDeleted },
            sections = sync.sections.filter { !it.isArchived && !it.isDeleted },
            labels = sync.labels.filter { !it.isDeleted },
            collaborators = sync.collaborators,
            collaboratorStates = sync.collaboratorStates,
            user = sync.user,
        )
    }
}

/** A project row in the picker; [depth] is how far it's nested under other projects. */
data class ProjectEntry(val project: TodoistProject, val depth: Int)
