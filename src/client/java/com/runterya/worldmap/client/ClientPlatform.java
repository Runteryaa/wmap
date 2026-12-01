package com.runterya.worldmap.client;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.MappingResolver;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Bridges small vanilla client API differences between the supported game versions. */
public final class ClientPlatform {
    private static final String SOURCE_NAMESPACE = "official";
    private static final MappingResolver MAPPINGS = FabricLoader.getInstance().getMappingResolver();

    private ClientPlatform() {}

    private static final String CATEGORY_CLASS = "net.minecraft.client.KeyMapping$Category";

    public static KeyMapping createKeyMapping(String translationKey, boolean mapKey, KeyMapping.Category category) {
        try {
            // The key code must be read at runtime: the constants changed meaning between versions
            // (26.1 uses GLFW keysyms, 26.3 uses keyboard scancodes), so an inlined value would be wrong.
            int keyCode = getInputConstant(mapKey ? "KEY_M" : "KEY_B");
            Constructor<?>[] constructors = KeyMapping.class.getConstructors();

            // Every supported version has (String, int, Category), which already means "keyboard key".
            // Parameter types are matched by name: a mod that is added live (Hotwire) can see classes
            // that are equal in name but not identical, and an identity check then falls through to the
            // old constructor shape and fails on the renamed enum constant.
            for (Constructor<?> constructor : constructors) {
                Class<?>[] parameters = constructor.getParameterTypes();
                if (parameters.length == 3 && hasName(parameters[0], "java.lang.String")
                    && hasName(parameters[1], "int") && hasName(parameters[2], CATEGORY_CLASS)) {
                    return KeyMappingHelper.registerKeyMapping((KeyMapping) constructor.newInstance(
                        translationKey, keyCode, categoryFor(parameters[2], category)));
                }
            }

            // Older shape only: (String, InputConstants.Type, int, Category[, int]).
            for (Constructor<?> constructor : constructors) {
                Class<?>[] parameters = constructor.getParameterTypes();
                if (parameters.length >= 4 && hasName(parameters[0], "java.lang.String")
                    && parameters[1].isEnum() && hasName(parameters[2], "int")
                    && hasName(parameters[3], CATEGORY_CLASS)) {
                    Object keyboardType = findKeyboardType(parameters[1]);
                    Object targetCategory = categoryFor(parameters[3], category);
                    if (parameters.length == 5) {
                        return KeyMappingHelper.registerKeyMapping((KeyMapping) constructor.newInstance(
                            translationKey, keyboardType, keyCode, targetCategory, 0));
                    }
                    return KeyMappingHelper.registerKeyMapping((KeyMapping) constructor.newInstance(
                        translationKey, keyboardType, keyCode, targetCategory));
                }
            }
            throw new NoSuchMethodException("No supported KeyMapping constructor was found");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not create a key mapping for this Minecraft version", e);
        }
    }

    private static boolean hasName(Class<?> type, String name) {
        return type.getName().equals(name);
    }

    /**
     * Returns the category in the class space the constructor expects. Normally it already is, but a
     * live-added mod can hold a category created from another copy of the class, so it is registered
     * again by its id for the copy that the constructor uses.
     */
    private static Object categoryFor(Class<?> expected, KeyMapping.Category category) throws ReflectiveOperationException {
        if (expected.isInstance(category)) {
            return category;
        }
        Object id = category.id();
        for (Method method : expected.getMethods()) {
            if (method.getName().equals("register") && method.getParameterCount() == 1
                && method.getReturnType() == expected) {
                try {
                    method.setAccessible(true);
                    return method.invoke(null, id);
                } catch (RuntimeException ignored) {
                    // Try another overload.
                }
            }
        }
        throw new NoSuchMethodException("No way to obtain " + expected.getName() + " in this class space");
    }

    /**
     * Resolves the keyboard input constant for the 4-argument constructor.
     * 26.3 renamed {@code KEYSYM} to {@code KEYBOARD}, so the name must not be hardcoded.
     */
    private static Object findKeyboardType(Class<?> enumType) throws ReflectiveOperationException {
        @SuppressWarnings({"rawtypes", "unchecked"})
        Class<? extends Enum> type = (Class<? extends Enum>) enumType.asSubclass(Enum.class);
        for (String name : new String[] {"KEYSYM", "KEYBOARD"}) {
            try {
                return Enum.valueOf(type, name);
            } catch (IllegalArgumentException ignored) {
                // Try the next spelling.
            }
        }
        // Last resort for a future rename: pick the first constant that is not the mouse one.
        for (Object constant : type.getEnumConstants()) {
            if (!"MOUSE".equals(((Enum<?>) constant).name())) {
                return constant;
            }
        }
        throw new NoSuchMethodException("No keyboard input type in " + enumType.getName());
    }

    private static int getInputConstant(String fieldName) throws ReflectiveOperationException {
        String className = "com.mojang.blaze3d.platform.InputConstants";
        Class<?> inputConstants = Class.forName(MAPPINGS.mapClassName(SOURCE_NAMESPACE, className));
        String runtimeField = MAPPINGS.mapFieldName(SOURCE_NAMESPACE, className, fieldName, "I");
        Field field = inputConstants.getField(runtimeField);
        return field.getInt(null);
    }

    public static void setScreen(Minecraft minecraft, Screen screen) {
        try {
            Class<?> screenClass = mappedClass("net.minecraft.client.gui.screens.Screen");
            String screenDescriptor = "(Lnet/minecraft/client/gui/screens/Screen;)V";

            try {
                Method setScreen = minecraft.getClass().getMethod(mappedMethod(
                    "net.minecraft.client.Minecraft", "setScreen", screenDescriptor
                ), screenClass);
                setScreen.invoke(minecraft, screen);
                return;
            } catch (NoSuchMethodException ignored) {
                // 26.2 moved screen management onto Minecraft.gui.
            }

            String minecraftName = "net.minecraft.client.Minecraft";
            String guiName = "net.minecraft.client.gui.Gui";
            String guiDescriptor = "Lnet/minecraft/client/gui/Gui;";
            Field guiField = minecraft.getClass().getField(MAPPINGS.mapFieldName(
                SOURCE_NAMESPACE, minecraftName, "gui", guiDescriptor
            ));
            Object gui = guiField.get(minecraft);
            Method setScreen = mappedClass(guiName).getMethod(
                mappedMethod(guiName, "setScreen", screenDescriptor), screenClass
            );
            setScreen.invoke(gui, screen);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not change screens for this Minecraft version", e);
        }
    }

    public static boolean isScreen(Minecraft minecraft, Class<? extends Screen> screenType) {
        try {
            Object currentScreen;
            String minecraftName = "net.minecraft.client.Minecraft";
            String screenDescriptor = "Lnet/minecraft/client/gui/screens/Screen;";
            try {
                Field screenField = mappedField(minecraft.getClass(), minecraftName, "screen", screenDescriptor);
                currentScreen = screenField.get(minecraft);
            } catch (NoSuchFieldException ignored) {
                String guiName = "net.minecraft.client.gui.Gui";
                String guiDescriptor = "Lnet/minecraft/client/gui/Gui;";
                Field guiField = mappedField(minecraft.getClass(), minecraftName, "gui", guiDescriptor);
                Object gui = guiField.get(minecraft);
                Field screenField = mappedField(gui.getClass(), guiName, "screen", screenDescriptor);
                currentScreen = screenField.get(gui);
            }
            return screenType.isInstance(currentScreen);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not inspect the current screen for this Minecraft version", e);
        }
    }

    private static Class<?> mappedClass(String officialName) throws ClassNotFoundException {
        return Class.forName(MAPPINGS.mapClassName(SOURCE_NAMESPACE, officialName));
    }

    private static Field mappedField(Class<?> runtimeOwner, String officialOwner, String name, String descriptor)
        throws NoSuchFieldException {
        String runtimeName = MAPPINGS.mapFieldName(SOURCE_NAMESPACE, officialOwner, name, descriptor);
        try {
            return runtimeOwner.getField(runtimeName);
        } catch (NoSuchFieldException ignored) {
            Field field = runtimeOwner.getDeclaredField(runtimeName);
            field.setAccessible(true);
            return field;
        }
    }

    private static String mappedMethod(String owner, String name, String descriptor) {
        return MAPPINGS.mapMethodName(SOURCE_NAMESPACE, owner, name, descriptor);
    }
}
