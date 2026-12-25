import React, { createContext, useContext } from 'react';

export const ModalPortalContext = createContext(null);

export function useModalPortalContainer() {
  return useContext(ModalPortalContext);
}
