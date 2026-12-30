if(DEFINED RUNLOCAL_SPIRV_INCLUDE_DIR AND EXISTS "${RUNLOCAL_SPIRV_INCLUDE_DIR}/spirv/unified1/spirv.hpp")
    if(NOT TARGET SPIRV-Headers::SPIRV-Headers)
        add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)
        set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES
            INTERFACE_INCLUDE_DIRECTORIES "${RUNLOCAL_SPIRV_INCLUDE_DIR}")
    endif()
    set(SPIRV-Headers_FOUND TRUE)
endif()
