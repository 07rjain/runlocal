if(DEFINED RUNLOCAL_VULKAN_INCLUDE_DIR AND EXISTS "${RUNLOCAL_VULKAN_INCLUDE_DIR}/vulkan/vulkan.hpp")
    set(Vulkan_INCLUDE_DIRS "${RUNLOCAL_VULKAN_INCLUDE_DIR}")
    set(Vulkan_INCLUDE_DIR "${RUNLOCAL_VULKAN_INCLUDE_DIR}")

    if(ANDROID)
        # libvulkan.so is a public Android NDK system library (API 24+, minSdk is 31).
        set(Vulkan_LIBRARIES vulkan)
        set(Vulkan_LIBRARY vulkan)
    else()
        find_library(Vulkan_LIBRARY NAMES vulkan vulkan-1)
        set(Vulkan_LIBRARIES "${Vulkan_LIBRARY}")
    endif()

    if(NOT Vulkan_GLSLC_EXECUTABLE)
        set(_glslc_hints "")
        if(DEFINED ANDROID_NDK)
            list(APPEND _glslc_hints
                "${ANDROID_NDK}/shader-tools/linux-x86_64"
                "${ANDROID_NDK}/shader-tools/darwin-x86_64"
                "${ANDROID_NDK}/shader-tools/windows-x86_64")
        endif()
        if(DEFINED ENV{ANDROID_NDK_HOME})
            list(APPEND _glslc_hints
                "$ENV{ANDROID_NDK_HOME}/shader-tools/linux-x86_64"
                "$ENV{ANDROID_NDK_HOME}/shader-tools/darwin-x86_64")
        endif()
        find_program(Vulkan_GLSLC_EXECUTABLE NAMES glslc HINTS ${_glslc_hints} NO_CMAKE_FIND_ROOT_PATH)
    endif()

    if(Vulkan_GLSLC_EXECUTABLE)
        set(Vulkan_glslc_FOUND TRUE)
    endif()

    if(NOT TARGET Vulkan::Headers)
        add_library(Vulkan::Headers INTERFACE IMPORTED)
        set_target_properties(Vulkan::Headers PROPERTIES
            INTERFACE_INCLUDE_DIRECTORIES "${Vulkan_INCLUDE_DIR}")
    endif()
    if(NOT TARGET Vulkan::Vulkan)
        add_library(Vulkan::Vulkan INTERFACE IMPORTED)
        set_target_properties(Vulkan::Vulkan PROPERTIES
            INTERFACE_INCLUDE_DIRECTORIES "${Vulkan_INCLUDE_DIR}"
            INTERFACE_LINK_LIBRARIES "${Vulkan_LIBRARIES}")
    endif()

    include(FindPackageHandleStandardArgs)
    find_package_handle_standard_args(Vulkan
        REQUIRED_VARS Vulkan_INCLUDE_DIR Vulkan_LIBRARIES
        HANDLE_COMPONENTS)
endif()
