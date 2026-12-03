/**
 * 
 */
package org.integratedmodelling.klab.test;

import static org.junit.Assert.assertEquals;

import java.util.Random;

import org.integratedmodelling.klab.api.observations.scale.IScale;
import org.integratedmodelling.klab.api.observations.scale.time.ITime;
import org.integratedmodelling.klab.common.Geometry;
import org.integratedmodelling.klab.components.geospace.extents.Space;
import org.integratedmodelling.klab.components.time.extents.Time;
import org.integratedmodelling.klab.components.time.extents.TimeInstant;
import org.integratedmodelling.klab.data.storage.FileMappedStorage;
import org.integratedmodelling.klab.scale.Scale;
import org.integratedmodelling.klab.test.storage.MemoryBackedAdaptiveStorage;
import org.junit.Test;

/**
 * Runs various scale subsetting and indexing tests using regular and irregular
 * space and time extents.
 * 
 * @author ferdinando.villa
 *
 */
public class StorageTests {

	private static final int GRID_WIDTH = 10;

	private static Scale temporalGrid() {
		Time time = Time.create(ITime.Type.GRID, ITime.Resolution.Type.YEAR, 1.0,
				TimeInstant.create(2020), TimeInstant.create(2030), null);
		Geometry grid = Geometry.create("S2(10,10){bbox=[0 10 0 10],proj=EPSG:4326}");
		return Scale.create(time, Space.create(grid.getDimensions().get(0), null));
	}

	private static IScale locateCell(Scale scale, int timeStep, int x, int y) {
		// Extent zero represents initialization.
		return scale.at(scale.getTime().getExtent(timeStep + 1)).at(x * GRID_WIDTH + y);
	}

	@Test
	public void readwrite() {

		// 10x10x10
		Scale scale = temporalGrid();
		MemoryBackedAdaptiveStorage<Integer> storage = new MemoryBackedAdaptiveStorage<Integer>(scale,
				Integer.class);

		System.out.println("WRITING:");
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = time * ((spaceX * 100) + spaceY);
					// first slice should be all 0s, then predictable values
					storage.put(value, locator);
					System.out.print(String.format("%04d", value) + " ");
				}
			}
			System.out.println();
		}

		System.out.println("\nREADING:");
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = storage.get(locator);
					System.out.print(String.format("%04d", value) + " ");
				}
			}
			System.out.println();
		}

		// now for the actual test
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					assert (storage.get(locator).equals((time * ((spaceX * 100) + spaceY))));
				}
			}
		}

	}

	@Test
	public void singlevalued() {

		/*
		 * Write the same value 1000 times and check we return it and store only one slice.
		 */
		Scale scale = temporalGrid();
		MemoryBackedAdaptiveStorage<Integer> storage = new MemoryBackedAdaptiveStorage<Integer>(scale,
				Integer.class);

		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = 200;
					storage.put(value, locator);
				}
			}
		}

		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = storage.get(locator);
					assert (value == 200);
				}
			}
		}

		assertEquals(1, storage.getBackendSliceCount());

	}

	@Test
	public void repeating() {

		/*
		 * Write the same array 9 times, then change it, and check that there are 2
		 * slices in storage.
		 */
		Random random = new Random();
		int[][] source = new int[10][10];

		for (int i = 0; i < 10; i++) {
			for (int j = 0; j < 10; j++) {
				source[i][j] = (int) (random.nextDouble() * 9999.0);
			}
		}

		// 10x10x10
		Scale scale = temporalGrid();
		MemoryBackedAdaptiveStorage<Integer> storage = new MemoryBackedAdaptiveStorage<Integer>(scale,
				Integer.class);

		System.out.println("WRITING:");
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = time < 9 ? source[spaceX][spaceY] : source[spaceX][spaceY] - 25;
					// first slice should be all 0s, then predictable values
					storage.put(value, locator);
					System.out.print(String.format("%04d", value) + " ");
				}
			}
			System.out.println();
		}

		System.out.println("\nREADING:");
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = storage.get(locator);
					System.out.print(String.format("%04d", value) + " ");
				}
			}
			System.out.println();
		}

		// now for the actual test
		for (int time = 0; time < 10; time++) {
			for (int spaceX = 0; spaceX < 10; spaceX++) {
				for (int spaceY = 0; spaceY < 10; spaceY++) {
					IScale locator = locateCell(scale, time, spaceX, spaceY);
					int value = time < 9 ? source[spaceX][spaceY] : source[spaceX][spaceY] - 25;
					assert (storage.get(locator).equals(value));
				}
			}
		}

		assert (storage.getSliceCount() == 2);

	}

	@Test
	public void readwrite_mapped() {

		// 10x10x10
		Scale scale = temporalGrid();
		try (FileMappedStorage<Integer> storage = new FileMappedStorage<Integer>(scale, Integer.class)) {

			System.out.println("WRITING:");
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = time * ((spaceX * 100) + spaceY);
						// first slice should be all 0s, then predictable values
						storage.put(value, locator);
						System.out.print(String.format("%04d", value) + " ");
					}
				}
				System.out.println();
			}

			System.out.println("\nREADING:");
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = storage.get(locator);
						System.out.print(String.format("%04d", value) + " ");
					}
				}
				System.out.println();
			}

			// now for the actual test
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						assert (storage.get(locator).equals((time * ((spaceX * 100) + spaceY))));
					}
				}
			}
		}
	}

	@Test
	public void singlevalued_mapped() {

		/*
		 * Write the same value 1000 times and check we return it and store only one slice.
		 */
		Scale scale = temporalGrid();
		try (FileMappedStorage<Integer> storage = new FileMappedStorage<Integer>(scale, Integer.class)) {

			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = 200;
						storage.put(value, locator);
					}
				}
			}

			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = storage.get(locator);
						assert (value == 200);
					}
				}
			}

			assert (storage.getBackendSliceCount() == 1);

		}

	}

	@Test
	public void repeating_mapped() {

		/*
		 * Write the same array 9 times, then change it, and check that there are 2
		 * slices in storage.
		 */
		Random random = new Random();
		int[][] source = new int[10][10];

		for (int i = 0; i < 10; i++) {
			for (int j = 0; j < 10; j++) {
				source[i][j] = (int) (random.nextDouble() * 9999.0);
			}
		}

		// 10x10x10
		Scale scale = temporalGrid();

		try (FileMappedStorage<Integer> storage = new FileMappedStorage<Integer>(scale, Integer.class)) {

			System.out.println("WRITING:");
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = time < 9 ? source[spaceX][spaceY] : source[spaceX][spaceY] - 25;
						// first slice should be all 0s, then predictable values
						storage.put(value, locator);
						System.out.print(String.format("%04d", value) + " ");
					}
				}
				System.out.println();
			}

			System.out.println("\nREADING:");
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					System.out.print(spaceX == 0 ? "\nT" + time + ": " : "\n    ");
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = storage.get(locator);
						System.out.print(String.format("%04d", value) + " ");
					}
				}
				System.out.println();
			}

			// now for the actual test
			for (int time = 0; time < 10; time++) {
				for (int spaceX = 0; spaceX < 10; spaceX++) {
					for (int spaceY = 0; spaceY < 10; spaceY++) {
						IScale locator = locateCell(scale, time, spaceX, spaceY);
						int value = time < 9 ? source[spaceX][spaceY] : source[spaceX][spaceY] - 25;
						assert (storage.get(locator).equals(value));
					}
				}
			}

			assert (storage.getSliceCount() == 2);

		}

	}

}
