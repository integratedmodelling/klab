package org.integratedmodelling.klab.ide.kim;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceChangeEvent;
import org.eclipse.core.resources.IResourceChangeListener;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.IResourceDeltaVisitor;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.integratedmodelling.kim.model.Kim;
import org.integratedmodelling.klab.api.monitoring.IMessage;
import org.integratedmodelling.klab.ide.Activator;
import org.integratedmodelling.klab.ide.navigator.e3.KlabNavigator;
import org.integratedmodelling.klab.rest.ProjectLoadRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KimResourceListener implements IResourceChangeListener {

    private static Logger logger = LoggerFactory.getLogger(KimResourceListener.class);
    
	class DeltaPrinter implements IResourceDeltaVisitor {
		public boolean visit(IResourceDelta delta) {
//            IResource res = delta.getResource();
			switch (delta.getKind()) {
//			case IResourceDelta.ADDED:
//				break;
//			case IResourceDelta.REMOVED:
//				if (delta.getResource() instanceof IProject) {
//					logger.debug("PROJECT REMOVED: " + delta.getResource());
//				}
//				break;
			case IResourceDelta.CHANGED:
				if (delta.getResource() instanceof IProject) {
					// TODO may be already there
					logger.debug("PROJECT ADDED: " + delta.getResource());
					return false;
				}
				break;
			}
			return true; // visit the children
		}
	}

	/**
	 * Roots of the k.LAB projects that were added to the workspace (import, clone, new project) or
	 * reopened in this change.
	 */
	private List<File> getAddedKimProjects(IResourceDelta rootDelta) {
		List<File> ret = new ArrayList<>();
		for (IResourceDelta delta : rootDelta.getAffectedChildren()) {
			if (!(delta.getResource() instanceof IProject)) {
				continue;
			}
			IProject project = (IProject) delta.getResource();
			boolean added = delta.getKind() == IResourceDelta.ADDED;
			boolean opened = delta.getKind() == IResourceDelta.CHANGED
					&& (delta.getFlags() & IResourceDelta.OPEN) != 0;
			if ((added || opened) && project.isOpen() && project.getLocation() != null) {
				File root = project.getLocation().toFile();
				if (Kim.INSTANCE.isKimProject(root)) {
					ret.add(root);
				}
			}
		}
		return ret;
	}

	/**
	 * Load new projects in the modeller and tell the engine about them, so that they can be used
	 * without restarting either. Both sides ignore projects they already have loaded, so this is
	 * harmless for projects created through the engine (new project wizard). If the engine is not
	 * running, the projects are sent when it connects.
	 */
	private void loadProjects(List<File> roots) {
		Job job = new Job("Loading k.LAB projects") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				try {
					logger.info("loading new k.LAB projects: " + roots);
					Activator.get().reloadWorkspace();
					Activator.post(IMessage.MessageClass.ProjectLifecycle, IMessage.Type.NotifyProjects,
							new ProjectLoadRequest(roots));
				} catch (Throwable e) {
					logger.error("error loading new k.LAB projects " + roots, e);
				}
				KlabNavigator.refresh();
				return Status.OK_STATUS;
			}
		};
		job.setSystem(true);
		job.schedule();
	}

	@Override
	public void resourceChanged(IResourceChangeEvent event) {

		try {
			IResource res = event.getResource();
			switch (event.getType()) {
			case IResourceChangeEvent.PRE_CLOSE:
//				System.out.print("Project ");
//				System.out.print(res.getFullPath());
//				logger.debug(" is about to close.");
				Kim.INSTANCE.closeProject(res.getProject().getName());
				logger.debug("PROJECT CLOSED: " + res.getProject().getName());
				KlabNavigator.refresh();
				// TODO call the engine?
				break;
			case IResourceChangeEvent.PRE_DELETE:
				logger.debug("Project "+res.getFullPath()+" is about to be deleted.");
//                Kim.INSTANCE.closeProject(res.getProject().getName());
				break;
			case IResourceChangeEvent.POST_CHANGE:
				if (event.getSource() instanceof IWorkspace && event.getDelta() != null) {
					List<File> added = getAddedKimProjects(event.getDelta());
					if (!added.isEmpty()) {
						loadProjects(added);
					}
				}
				break;
			case IResourceChangeEvent.PRE_BUILD:
//                logger.debug("Build about to run.");
				event.getDelta().accept(new DeltaPrinter());
				break;
			case IResourceChangeEvent.POST_BUILD:
//                logger.debug("Build complete.");
				event.getDelta().accept(new DeltaPrinter());
				break;
			default:
				event.getDelta().accept(new DeltaPrinter());
			}
		} catch (Exception e) {
			// diocan
		}
	}
}
